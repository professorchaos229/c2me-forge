// Vanilla Minecraft noise, transcribed for OpenCL C.
//
// Independent implementation written against Minecraft 1.20.1's own sources
// (ImprovedNoise, PerlinNoise, NormalNoise, SimplexNoise, Mth). It carries no code from
// upstream C2ME's proprietary OpenCL module.
//
// Parity notes, all load-bearing:
//   * The scalar type is C2ME_REAL, which is double unless the host says otherwise.
//     Minecraft's worldgen is double throughout, and evaluating any of this in float diverges
//     visibly -- terrain seams at chunk borders, biomes shifted. Kernels must therefore be
//     built for a device advertising cl_khr_fp64 in the normal case.
//
//     The float build exists to answer one question -- how much of this kernel's cost is
//     double-precision arithmetic -- and its output does not match the CPU. See CLContext.
//
//     Buffer parameters stay double regardless: the host uploads doubles, and reading them
//     into a C2ME_REAL converts on the way in. Only the arithmetic changes width.
//   * Mth.floor is not floor(): it truncates toward zero then steps down for negatives. On the
//     negative side of the world the two disagree, so it is spelled out rather than mapped to
//     the OpenCL builtin.
//   * The permutation table is indexed with & 255 and the gradient with & 15, exactly as
//     vanilla does; the masks are what keep the lookup in range for negative coordinates.

#pragma OPENCL EXTENSION cl_khr_fp64 : enable

// The width of every computed value. The host defines this to float to measure how much of a
// kernel's cost is double-precision arithmetic; nothing else should ever change it, because the
// answers stop matching the CPU when it does.
#ifndef C2ME_REAL
#define C2ME_REAL double
#endif

// Contraction must be OFF. OpenCL compilers fuse a*b+c into fma() by default, which is *more*
// accurate than evaluating the two operations separately -- and therefore wrong here, because
// Java does not fuse and the results must match bit for bit. Leaving this on shows up as a
// relative error around 1e-11 that accumulates through the octave loop.
//
// Unless the host has explicitly given up vanilla parity (config vanillaParity = false, which
// defines C2ME_FAST_MATH): then fusing is pure speed and the accuracy difference is accepted.
#ifndef C2ME_FAST_MATH
#pragma OPENCL FP_CONTRACT OFF
#endif

// SimplexNoise.GRADIENT, flattened to 3 ints per entry.
__constant int C2ME_GRADIENT[16][3] = {
    { 1, 1, 0}, {-1, 1, 0}, { 1,-1, 0}, {-1,-1, 0},
    { 1, 0, 1}, {-1, 0, 1}, { 1, 0,-1}, {-1, 0,-1},
    { 0, 1, 1}, { 0,-1, 1}, { 0, 1,-1}, { 0,-1,-1},
    { 1, 1, 0}, { 0,-1, 1}, {-1, 1, 0}, { 0,-1,-1}
};

// Mth.floor
static inline int c2me_floor(C2ME_REAL v) {
    int i = (int) v;
    return v < (C2ME_REAL) i ? i - 1 : i;
}

// Mth.smoothstep
static inline C2ME_REAL c2me_smoothstep(C2ME_REAL t) {
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

// Mth.lerp
static inline C2ME_REAL c2me_lerp(C2ME_REAL t, C2ME_REAL a, C2ME_REAL b) {
    return a + t * (b - a);
}

static inline C2ME_REAL c2me_lerp2(C2ME_REAL tx, C2ME_REAL ty, C2ME_REAL a, C2ME_REAL b, C2ME_REAL c, C2ME_REAL d) {
    return c2me_lerp(ty, c2me_lerp(tx, a, b), c2me_lerp(tx, c, d));
}

static inline C2ME_REAL c2me_lerp3(C2ME_REAL tx, C2ME_REAL ty, C2ME_REAL tz,
                         C2ME_REAL a, C2ME_REAL b, C2ME_REAL c, C2ME_REAL d,
                         C2ME_REAL e, C2ME_REAL f, C2ME_REAL g, C2ME_REAL h) {
    return c2me_lerp(tz, c2me_lerp2(tx, ty, a, b, c, d), c2me_lerp2(tx, ty, e, f, g, h));
}

// SimplexNoise.dot against a gradient row
static inline C2ME_REAL c2me_grad_dot(int hash, C2ME_REAL x, C2ME_REAL y, C2ME_REAL z) {
    int g = hash & 15;
    return (C2ME_REAL) C2ME_GRADIENT[g][0] * x
         + (C2ME_REAL) C2ME_GRADIENT[g][1] * y
         + (C2ME_REAL) C2ME_GRADIENT[g][2] * z;
}

// ImprovedNoise.p(int): the permutation table is uploaded as one byte per entry, 256 per
// octave, and read unsigned.
static inline int c2me_perm(__global const uchar* p, int i) {
    return (int) p[i & 255];
}

// ---------------------------------------------------------------------------------------
// ImprovedNoise
//
// One octave. `perm` points at this octave's 256-byte permutation table; ox/oy/oz are the
// octave's origin offsets (ImprovedNoise.xo/yo/zo).
//
// yClamp/yClampGap reproduce the deprecated five-argument noise() used by the "shift" density
// functions: when the gap is non-zero the y fraction is quantised. Passing gap = 0 gives the
// ordinary three-argument behaviour.
// ---------------------------------------------------------------------------------------
static inline C2ME_REAL c2me_improved_noise(__global const uchar* perm,
                                  C2ME_REAL ox, C2ME_REAL oy, C2ME_REAL oz,
                                  C2ME_REAL x, C2ME_REAL y, C2ME_REAL z,
                                  C2ME_REAL yClampGap, C2ME_REAL yClamp) {
    C2ME_REAL d0 = x + ox;
    C2ME_REAL d1 = y + oy;
    C2ME_REAL d2 = z + oz;
    int i = c2me_floor(d0);
    int j = c2me_floor(d1);
    int k = c2me_floor(d2);
    C2ME_REAL d3 = d0 - (C2ME_REAL) i;
    C2ME_REAL d4 = d1 - (C2ME_REAL) j;
    C2ME_REAL d5 = d2 - (C2ME_REAL) k;

    C2ME_REAL d6 = 0.0;
    if (yClampGap != 0.0) {
        C2ME_REAL d7 = (yClamp >= 0.0 && yClamp < d4) ? yClamp : d4;
        // 1.0E-7F widened to C2ME_REAL, matching vanilla's (C2ME_REAL) 1.0E-7F
        d6 = (C2ME_REAL) c2me_floor(d7 / yClampGap + (C2ME_REAL) 1.0E-7f) * yClampGap;
    }

    C2ME_REAL fy = d4 - d6;

    int pi  = c2me_perm(perm, i);
    int pj  = c2me_perm(perm, i + 1);
    int k0  = c2me_perm(perm, pi + j);
    int l0  = c2me_perm(perm, pi + j + 1);
    int i1  = c2me_perm(perm, pj + j);
    int j1  = c2me_perm(perm, pj + j + 1);

    C2ME_REAL v0 = c2me_grad_dot(c2me_perm(perm, k0 + k),       d3,       fy,       d5);
    C2ME_REAL v1 = c2me_grad_dot(c2me_perm(perm, i1 + k),       d3 - 1.0, fy,       d5);
    C2ME_REAL v2 = c2me_grad_dot(c2me_perm(perm, l0 + k),       d3,       fy - 1.0, d5);
    C2ME_REAL v3 = c2me_grad_dot(c2me_perm(perm, j1 + k),       d3 - 1.0, fy - 1.0, d5);
    C2ME_REAL v4 = c2me_grad_dot(c2me_perm(perm, k0 + k + 1),   d3,       fy,       d5 - 1.0);
    C2ME_REAL v5 = c2me_grad_dot(c2me_perm(perm, i1 + k + 1),   d3 - 1.0, fy,       d5 - 1.0);
    C2ME_REAL v6 = c2me_grad_dot(c2me_perm(perm, l0 + k + 1),   d3,       fy - 1.0, d5 - 1.0);
    C2ME_REAL v7 = c2me_grad_dot(c2me_perm(perm, j1 + k + 1),   d3 - 1.0, fy - 1.0, d5 - 1.0);

    C2ME_REAL tx = c2me_smoothstep(d3);
    C2ME_REAL ty = c2me_smoothstep(d4);
    C2ME_REAL tz = c2me_smoothstep(d5);
    return c2me_lerp3(tx, ty, tz, v0, v1, v2, v3, v4, v5, v6, v7);
}

// Mth.lfloor -- 64-bit. wrap() uses this rather than the int version, and the difference is
// real: an int floor overflows once |v| passes ~2^31, which is reachable after the division
// below only for absurd coordinates, but the truncation semantics must match regardless.
static inline long c2me_lfloor(C2ME_REAL v) {
    long i = (long) v;
    return v < (C2ME_REAL) i ? i - 1L : i;
}

// PerlinNoise.wrap: keeps coordinates in a range where C2ME_REAL precision still resolves the
// lattice. Dropping it makes far-out terrain drift out of parity.
static inline C2ME_REAL c2me_wrap(C2ME_REAL v) {
    return v - (C2ME_REAL) c2me_lfloor(v / 3.3554432E7 + 0.5) * 3.3554432E7;
}

// ---------------------------------------------------------------------------------------
// PerlinNoise: sum of octaves.
//
// `octaveMask` marks which octaves exist (vanilla allows holes, where noiseLevels[i] is null).
// `perm` is octaveCount consecutive 256-byte tables; `origins` is 3 doubles per octave;
// `amplitudes` is one C2ME_REAL per octave.
// ---------------------------------------------------------------------------------------
static inline C2ME_REAL c2me_perlin_noise(__global const uchar* perm,
                                __global const double* origins,
                                __global const double* amplitudes,
                                __global const uchar* octaveMask,
                                int octaveCount,
                                C2ME_REAL lowestFreqInputFactor,
                                C2ME_REAL lowestFreqValueFactor,
                                C2ME_REAL x, C2ME_REAL y, C2ME_REAL z) {
    C2ME_REAL total = 0.0;
    C2ME_REAL inputFactor = lowestFreqInputFactor;
    C2ME_REAL valueFactor = lowestFreqValueFactor;

    for (int i = 0; i < octaveCount; i++) {
        if (octaveMask[i] != 0) {
            C2ME_REAL n = c2me_improved_noise(
                perm + (i * 256),
                origins[i * 3 + 0], origins[i * 3 + 1], origins[i * 3 + 2],
                c2me_wrap(x * inputFactor),
                c2me_wrap(y * inputFactor),
                c2me_wrap(z * inputFactor),
                0.0, 0.0);
            total += amplitudes[i] * n * valueFactor;
        }
        inputFactor *= 2.0;
        valueFactor /= 2.0;
    }
    return total;
}

// ---------------------------------------------------------------------------------------
// NormalNoise: two PerlinNoise instances sampled at slightly different scales, summed and
// scaled by valueFactor. The second is offset by INPUT_FACTOR (1.0181268882175227).
// ---------------------------------------------------------------------------------------
#define C2ME_NORMAL_INPUT_FACTOR 1.0181268882175227

static inline C2ME_REAL c2me_normal_noise(__global const uchar* permA,
                                __global const double* originsA,
                                __global const double* amplitudesA,
                                __global const uchar* maskA,
                                int octavesA,
                                C2ME_REAL inputFactorA, C2ME_REAL valueFactorA,
                                __global const uchar* permB,
                                __global const double* originsB,
                                __global const double* amplitudesB,
                                __global const uchar* maskB,
                                int octavesB,
                                C2ME_REAL inputFactorB, C2ME_REAL valueFactorB,
                                C2ME_REAL valueFactor,
                                C2ME_REAL x, C2ME_REAL y, C2ME_REAL z) {
    C2ME_REAL s = x * C2ME_NORMAL_INPUT_FACTOR;
    C2ME_REAL t = y * C2ME_NORMAL_INPUT_FACTOR;
    C2ME_REAL u = z * C2ME_NORMAL_INPUT_FACTOR;
    C2ME_REAL a = c2me_perlin_noise(permA, originsA, amplitudesA, maskA, octavesA,
                                 inputFactorA, valueFactorA, x, y, z);
    C2ME_REAL b = c2me_perlin_noise(permB, originsB, amplitudesB, maskB, octavesB,
                                 inputFactorB, valueFactorB, s, t, u);
    return (a + b) * valueFactor;
}

// ---------------------------------------------------------------------------------------
// Indexed access.
//
// Generated kernels refer to noise by index rather than embedding its state, so that the
// source depends only on the shape of the density graph and not on the world seed. Keeping
// the source seed-independent is what lets a compiled program be cached and reused.
//
// Descriptor layout, 11 ints per noise (CLNoiseTable.DESC_STRIDE):
//   [0..4]  first  half: permOffset, originsOffset, amplitudesOffset, maskOffset, octaveCount
//   [5..9]  second half: same
//   [10]    offset into the doubles block of 5 factors:
//           inputFactorA, valueFactorA, inputFactorB, valueFactorB, valueFactor
// ---------------------------------------------------------------------------------------
#define C2ME_DESC_STRIDE 11

static inline C2ME_REAL c2me_perlin_indexed(__global const int* d, int base,
                                         __global const uchar* perms,
                                         __global const uchar* masks,
                                         __global const double* doubles,
                                         C2ME_REAL inputFactor, C2ME_REAL valueFactor,
                                         C2ME_REAL x, C2ME_REAL y, C2ME_REAL z) {
    int permOffset       = d[base + 0];
    int originsOffset    = d[base + 1];
    int amplitudesOffset = d[base + 2];
    int maskOffset       = d[base + 3];
    int octaveCount      = d[base + 4];

    C2ME_REAL total = 0.0;
    for (int i = 0; i < octaveCount; i++) {
        if (masks[maskOffset + i] != 0) {
            C2ME_REAL n = c2me_improved_noise(
                perms + permOffset + (i * 256),
                doubles[originsOffset + i * 3 + 0],
                doubles[originsOffset + i * 3 + 1],
                doubles[originsOffset + i * 3 + 2],
                c2me_wrap(x * inputFactor),
                c2me_wrap(y * inputFactor),
                c2me_wrap(z * inputFactor),
                0.0, 0.0);
            total += doubles[amplitudesOffset + i] * n * valueFactor;
        }
        inputFactor *= 2.0;
        valueFactor /= 2.0;
    }
    return total;
}

static inline C2ME_REAL c2me_noise_at(int index,
                                   __global const int* desc,
                                   __global const uchar* perms,
                                   __global const uchar* masks,
                                   __global const double* doubles,
                                   C2ME_REAL x, C2ME_REAL y, C2ME_REAL z) {
    int base = index * C2ME_DESC_STRIDE;
    int f = desc[base + 10];
    C2ME_REAL inputFactorA = doubles[f + 0];
    C2ME_REAL valueFactorA = doubles[f + 1];
    C2ME_REAL inputFactorB = doubles[f + 2];
    C2ME_REAL valueFactorB = doubles[f + 3];
    C2ME_REAL valueFactor  = doubles[f + 4];

    C2ME_REAL a = c2me_perlin_indexed(desc, base, perms, masks, doubles,
                                   inputFactorA, valueFactorA, x, y, z);
    C2ME_REAL b = c2me_perlin_indexed(desc, base + 5, perms, masks, doubles,
                                   inputFactorB, valueFactorB,
                                   x * C2ME_NORMAL_INPUT_FACTOR,
                                   y * C2ME_NORMAL_INPUT_FACTOR,
                                   z * C2ME_NORMAL_INPUT_FACTOR);
    return (a + b) * valueFactor;
}

// NoiseRouterData.QuantizedSpaghettiRarity. Step functions, so they must be transcribed
// exactly -- an interpolated approximation would change cave shape wholesale.
static inline C2ME_REAL c2me_spaghetti_rarity_2d(C2ME_REAL v) {
    if (v < -0.75) return 0.5;
    if (v < -0.5)  return 0.75;
    if (v < 0.5)   return 1.0;
    return v < 0.75 ? 2.0 : 3.0;
}

static inline C2ME_REAL c2me_spaghetti_rarity_3d(C2ME_REAL v) {
    if (v < -0.5) return 0.75;
    if (v < 0.0)  return 1.0;
    return v < 0.5 ? 1.5 : 2.0;
}

// ---------------------------------------------------------------------------------------
// BlendedNoise -- the main terrain shape function.
//
// Three PerlinNoise instances (minLimit, maxLimit, main) sampled directly by octave. Note it
// does NOT use PerlinNoise's amplitudes or lowest-frequency factors: it calls the octaves
// itself and divides by the running scale, so only the permutation tables and origins matter.
//
// Two details that are easy to get wrong and produce plausible-looking but wrong terrain:
//   * getOctaveNoise(i) indexes the octave array *in reverse*: noiseLevels[len - 1 - i].
//   * It calls the five-argument ImprovedNoise.noise, so the y-quantisation path is live.
//
// The min/max limit loops are skipped entirely when the blend factor saturates, exactly as
// vanilla does. That is a real short-circuit worth keeping -- it halves the work whenever the
// terrain is fully in one regime.
//
// Descriptor, 13 ints: three blocks of {permOffset, originsOffset, maskOffset, octaveCount}
// for minLimit, maxLimit and main, then the offset of 5 doubles:
// xzMultiplier, yMultiplier, xzFactor, yFactor, smearScaleMultiplier.
// ---------------------------------------------------------------------------------------
#define C2ME_BLENDED_STRIDE 13

static inline C2ME_REAL c2me_blended_octave(__global const int* d, int base, int octave,
                                         __global const uchar* perms,
                                         __global const uchar* masks,
                                         __global const double* doubles,
                                         C2ME_REAL x, C2ME_REAL y, C2ME_REAL z,
                                         C2ME_REAL gap, C2ME_REAL clamp_) {
    int octaveCount = d[base + 3];
    // reversed indexing, matching PerlinNoise.getOctaveNoise
    int i = octaveCount - 1 - octave;
    if (i < 0 || masks[d[base + 2] + i] == 0) return 0.0;
    int originsOffset = d[base + 1];
    return c2me_improved_noise(
        perms + d[base + 0] + (i * 256),
        doubles[originsOffset + i * 3 + 0],
        doubles[originsOffset + i * 3 + 1],
        doubles[originsOffset + i * 3 + 2],
        x, y, z, gap, clamp_);
}

static inline C2ME_REAL c2me_blended_noise(int index,
                                        __global const int* desc,
                                        __global const uchar* perms,
                                        __global const uchar* masks,
                                        __global const double* doubles,
                                        int bx, int by, int bz) {
    int base = index * C2ME_BLENDED_STRIDE;
    int f = desc[base + 12];
    C2ME_REAL xzMultiplier        = doubles[f + 0];
    C2ME_REAL yMultiplier         = doubles[f + 1];
    C2ME_REAL xzFactor            = doubles[f + 2];
    C2ME_REAL yFactor             = doubles[f + 3];
    C2ME_REAL smearScaleMultiplier = doubles[f + 4];

    C2ME_REAL d0 = (C2ME_REAL) bx * xzMultiplier;
    C2ME_REAL d1 = (C2ME_REAL) by * yMultiplier;
    C2ME_REAL d2 = (C2ME_REAL) bz * xzMultiplier;
    C2ME_REAL d3 = d0 / xzFactor;
    C2ME_REAL d4 = d1 / yFactor;
    C2ME_REAL d5 = d2 / xzFactor;
    C2ME_REAL d6 = yMultiplier * smearScaleMultiplier;
    C2ME_REAL d7 = d6 / yFactor;

    C2ME_REAL d10 = 0.0;
    C2ME_REAL scale = 1.0;
    for (int i = 0; i < 8; i++) {
        d10 += c2me_blended_octave(desc, base + 8, i, perms, masks, doubles,
                                   c2me_wrap(d3 * scale), c2me_wrap(d4 * scale),
                                   c2me_wrap(d5 * scale),
                                   d7 * scale, d4 * scale) / scale;
        scale /= 2.0;
    }

    C2ME_REAL blend = (d10 / 10.0 + 1.0) / 2.0;
    bool skipMin = blend >= 1.0;
    bool skipMax = blend <= 0.0;

    C2ME_REAL d8 = 0.0;
    C2ME_REAL d9 = 0.0;
    scale = 1.0;
    for (int j = 0; j < 16; j++) {
        C2ME_REAL d12 = c2me_wrap(d0 * scale);
        C2ME_REAL d13 = c2me_wrap(d1 * scale);
        C2ME_REAL d14 = c2me_wrap(d2 * scale);
        C2ME_REAL d15 = d6 * scale;
        if (!skipMin) {
            d8 += c2me_blended_octave(desc, base + 0, j, perms, masks, doubles,
                                      d12, d13, d14, d15, d1 * scale) / scale;
        }
        if (!skipMax) {
            d9 += c2me_blended_octave(desc, base + 4, j, perms, masks, doubles,
                                      d12, d13, d14, d15, d1 * scale) / scale;
        }
        scale /= 2.0;
    }

    // Mth.clampedLerp(a, b, t)
    C2ME_REAL a = d8 / 512.0;
    C2ME_REAL b = d9 / 512.0;
    C2ME_REAL lerped = blend < 0.0 ? a : (blend > 1.0 ? b : a + blend * (b - a));
    return lerped / 128.0;
}

// ---------------------------------------------------------------------------------------
// SimplexNoise (2D) and the End islands density function.
//
// Used only by the End. Included for completeness: without it any End graph reports itself
// unsupported and generates on the CPU.
//
// SimplexNoise keeps a 512-entry permutation table of ints (not the 256 bytes ImprovedNoise
// uses), and indexes it with & 255. Its gradient table is the same one.
// ---------------------------------------------------------------------------------------
#define C2ME_F2 0.3660254037844386   // 0.5 * (sqrt(3) - 1)
#define C2ME_G2 0.21132486540518713  // (3 - sqrt(3)) / 6

static inline int c2me_simplex_perm(__global const int* p, int i) {
    return p[i & 255];
}

static inline C2ME_REAL c2me_corner_noise_3d(int hash, C2ME_REAL x, C2ME_REAL y, C2ME_REAL z, C2ME_REAL falloff) {
    C2ME_REAL d1 = falloff - x * x - y * y - z * z;
    if (d1 < 0.0) return 0.0;
    d1 *= d1;
    return d1 * d1 * c2me_grad_dot(hash, x, y, z);
}

static inline C2ME_REAL c2me_simplex_2d(__global const int* p, C2ME_REAL x, C2ME_REAL y) {
    C2ME_REAL d0 = (x + y) * C2ME_F2;
    int i = c2me_floor(x + d0);
    int j = c2me_floor(y + d0);
    C2ME_REAL d1 = (C2ME_REAL)(i + j) * C2ME_G2;
    C2ME_REAL d2 = (C2ME_REAL) i - d1;
    C2ME_REAL d3 = (C2ME_REAL) j - d1;
    C2ME_REAL d4 = x - d2;
    C2ME_REAL d5 = y - d3;

    int k, l;
    if (d4 > d5) { k = 1; l = 0; } else { k = 0; l = 1; }

    C2ME_REAL d6 = d4 - (C2ME_REAL) k + C2ME_G2;
    C2ME_REAL d7 = d5 - (C2ME_REAL) l + C2ME_G2;
    C2ME_REAL d8 = d4 - 1.0 + 2.0 * C2ME_G2;
    C2ME_REAL d9 = d5 - 1.0 + 2.0 * C2ME_G2;

    int i1 = i & 255;
    int j1 = j & 255;
    int k1 = c2me_simplex_perm(p, i1 + c2me_simplex_perm(p, j1)) % 12;
    int l1 = c2me_simplex_perm(p, i1 + k + c2me_simplex_perm(p, j1 + l)) % 12;
    int i2 = c2me_simplex_perm(p, i1 + 1 + c2me_simplex_perm(p, j1 + 1)) % 12;

    C2ME_REAL d10 = c2me_corner_noise_3d(k1, d4, d5, 0.0, 0.5);
    C2ME_REAL d11 = c2me_corner_noise_3d(l1, d6, d7, 0.0, 0.5);
    C2ME_REAL d12 = c2me_corner_noise_3d(i2, d8, d9, 0.0, 0.5);
    return 70.0 * (d10 + d11 + d12);
}

// DensityFunctions.EndIslandDensityFunction.
//
// The 25x25 scan is vanilla's, not an approximation: island placement depends on every cell in
// that window clearing the -0.9 threshold. Integer division and remainder are signed here and
// must stay that way -- Java's / and % truncate toward zero, and so does OpenCL C's, so the
// negative-coordinate behaviour matches without special handling.
static inline C2ME_REAL c2me_end_islands(__global const int* p, int blockX, int blockZ) {
    int px = blockX / 8;
    int pz = blockZ / 8;
    int i = px / 2;
    int j = pz / 2;
    int k = px % 2;
    int l = pz % 2;

    float f = 100.0f - sqrt((float)(px * px + pz * pz)) * 8.0f;
    f = clamp(f, -100.0f, 80.0f);

    for (int i1 = -12; i1 <= 12; i1++) {
        for (int j1 = -12; j1 <= 12; j1++) {
            long k1 = (long)(i + i1);
            long l1 = (long)(j + j1);
            if (k1 * k1 + l1 * l1 > 4096L
                    && c2me_simplex_2d(p, (C2ME_REAL) k1, (C2ME_REAL) l1) < (C2ME_REAL) -0.9f) {
                float f1 = fmod(fabs((float) k1) * 3439.0f + fabs((float) l1) * 147.0f, 13.0f) + 9.0f;
                float f2 = (float)(k - i1 * 2);
                float f3 = (float)(l - j1 * 2);
                float f4 = 100.0f - sqrt(f2 * f2 + f3 * f3) * f1;
                f4 = clamp(f4, -100.0f, 80.0f);
                f = fmax(f, f4);
            }
        }
    }
    return ((C2ME_REAL) f - 8.0) / 128.0;
}

// --- splines ------------------------------------------------------------------------------
//
// A spline whose control values are all constants is data, not code. The kernel generator used
// to emit every one as an unrolled if/else chain with the control points as literals, and
// terrain splines nest -- a spline's values are often other splines -- so the expansion is
// combinatorial. On a modded pack that produced a 61.8 MB kernel with 74,517 branches in a
// single function, which the driver had not finished compiling after fifty minutes
// (docs/gpu-kernel-is-branches-not-math.md).
//
// This evaluates the same spline from a table instead: constant, so it costs no registers, and
// the segment search is a bounded loop with a ternary rather than a branch tree, so lanes that
// land in different segments do not serialise.
//
// The arithmetic below is copied statement for statement from the unrolled emitter, in the same
// order, because FP_CONTRACT is off and terrain has to stay bit-exact. Do not "simplify" it.
//
// Layout: locations[n], then values[n], then derivatives[n], one flat array.
static inline float c2me_spline_tab(float x, __constant const float* tab, int n) {
    __constant const float* loc = tab;
    __constant const float* val = tab + n;
    __constant const float* der = tab + 2 * n;

    // Below the first point, and at or beyond the last: linear extension off that point.
    // The emitter omits the multiply when the derivative is zero; 0*finite is 0, so the value
    // is identical either way.
    if (x < loc[0]) {
        return val[0] + der[0] * (x - loc[0]);
    }
    if (x >= loc[n - 1]) {
        return val[n - 1] + der[n - 1] * (x - loc[n - 1]);
    }

    // Largest i in [0, n-2] with x >= loc[i]. The unrolled form finds the same interval with an
    // else-if chain; this is the branchless equivalent.
    int i = 0;
    for (int k = 1; k <= n - 2; k++) {
        i = (x >= loc[k]) ? k : i;
    }

    float loc0 = loc[i];
    float loc1 = loc[i + 1];
    float t = (x - loc0) / (loc1 - loc0);
    float v0 = val[i];
    float v1 = val[i + 1];
    float span = loc1 - loc0;
    float a = der[i] * span - (v1 - v0);
    float b = -der[i + 1] * span + (v1 - v0);
    float lerpV = v0 + t * (v1 - v0);
    float lerpD = a + t * (b - a);
    return lerpV + t * (1.0f - t) * lerpD;
}

// The same spline, for control values that are computed rather than constant.
//
// Splines nest: a spline's control values are usually other splines or small arithmetic graphs,
// and those cannot go in a __constant table. The unrolled if/else chain exists so that only the
// one or two values the chosen interval needs are evaluated -- genuine laziness when a value
// hides a noise sample.
//
// When the values are cheap that trade is backwards on a GPU. Lanes in a wavefront land in
// different intervals, so the chain runs most of its arms anyway with lanes masked off, and the
// laziness saves nothing while the divergence still costs. Evaluating every value into a small
// private array and indexing it is then both shorter and faster. The caller decides which case
// it is; see CLGenContext.isCheap.
//
// Layout: locations[n] then derivatives[n] in the constant table; values passed separately.
// Arithmetic identical to c2me_spline_tab above, for the same bit-exactness reason.
static inline float c2me_spline_dyn(float x, const float* val,
                                    __constant const float* locder, int n) {
    __constant const float* loc = locder;
    __constant const float* der = locder + n;

    if (x < loc[0]) {
        return val[0] + der[0] * (x - loc[0]);
    }
    if (x >= loc[n - 1]) {
        return val[n - 1] + der[n - 1] * (x - loc[n - 1]);
    }

    int i = 0;
    for (int k = 1; k <= n - 2; k++) {
        i = (x >= loc[k]) ? k : i;
    }

    float loc0 = loc[i];
    float loc1 = loc[i + 1];
    float t = (x - loc0) / (loc1 - loc0);
    float v0 = val[i];
    float v1 = val[i + 1];
    float span = loc1 - loc0;
    float a = der[i] * span - (v1 - v0);
    float b = -der[i + 1] * span + (v1 - v0);
    float lerpV = v0 + t * (v1 - v0);
    float lerpD = a + t * (b - a);
    return lerpV + t * (1.0f - t) * lerpD;
}
