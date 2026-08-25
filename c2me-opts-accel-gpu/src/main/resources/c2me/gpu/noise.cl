// Vanilla Minecraft noise, transcribed for OpenCL C.
//
// Independent implementation written against Minecraft 1.20.1's own sources
// (ImprovedNoise, PerlinNoise, NormalNoise, SimplexNoise, Mth). It carries no code from
// upstream C2ME's proprietary OpenCL module.
//
// Parity notes, all load-bearing:
//   * Everything is double. Minecraft's worldgen is double throughout, and evaluating any of
//     this in float diverges visibly -- terrain seams at chunk borders, biomes shifted.
//     Kernels must therefore be built for a device advertising cl_khr_fp64.
//   * Mth.floor is not floor(): it truncates toward zero then steps down for negatives. On the
//     negative side of the world the two disagree, so it is spelled out rather than mapped to
//     the OpenCL builtin.
//   * The permutation table is indexed with & 255 and the gradient with & 15, exactly as
//     vanilla does; the masks are what keep the lookup in range for negative coordinates.

#pragma OPENCL EXTENSION cl_khr_fp64 : enable

// Contraction must be OFF. OpenCL compilers fuse a*b+c into fma() by default, which is *more*
// accurate than evaluating the two operations separately -- and therefore wrong here, because
// Java does not fuse and the results must match bit for bit. Leaving this on shows up as a
// relative error around 1e-11 that accumulates through the octave loop.
#pragma OPENCL FP_CONTRACT OFF

// SimplexNoise.GRADIENT, flattened to 3 ints per entry.
__constant int C2ME_GRADIENT[16][3] = {
    { 1, 1, 0}, {-1, 1, 0}, { 1,-1, 0}, {-1,-1, 0},
    { 1, 0, 1}, {-1, 0, 1}, { 1, 0,-1}, {-1, 0,-1},
    { 0, 1, 1}, { 0,-1, 1}, { 0, 1,-1}, { 0,-1,-1},
    { 1, 1, 0}, { 0,-1, 1}, {-1, 1, 0}, { 0,-1,-1}
};

// Mth.floor
static inline int c2me_floor(double v) {
    int i = (int) v;
    return v < (double) i ? i - 1 : i;
}

// Mth.smoothstep
static inline double c2me_smoothstep(double t) {
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

// Mth.lerp
static inline double c2me_lerp(double t, double a, double b) {
    return a + t * (b - a);
}

static inline double c2me_lerp2(double tx, double ty, double a, double b, double c, double d) {
    return c2me_lerp(ty, c2me_lerp(tx, a, b), c2me_lerp(tx, c, d));
}

static inline double c2me_lerp3(double tx, double ty, double tz,
                         double a, double b, double c, double d,
                         double e, double f, double g, double h) {
    return c2me_lerp(tz, c2me_lerp2(tx, ty, a, b, c, d), c2me_lerp2(tx, ty, e, f, g, h));
}

// SimplexNoise.dot against a gradient row
static inline double c2me_grad_dot(int hash, double x, double y, double z) {
    int g = hash & 15;
    return (double) C2ME_GRADIENT[g][0] * x
         + (double) C2ME_GRADIENT[g][1] * y
         + (double) C2ME_GRADIENT[g][2] * z;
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
static inline double c2me_improved_noise(__global const uchar* perm,
                                  double ox, double oy, double oz,
                                  double x, double y, double z,
                                  double yClampGap, double yClamp) {
    double d0 = x + ox;
    double d1 = y + oy;
    double d2 = z + oz;
    int i = c2me_floor(d0);
    int j = c2me_floor(d1);
    int k = c2me_floor(d2);
    double d3 = d0 - (double) i;
    double d4 = d1 - (double) j;
    double d5 = d2 - (double) k;

    double d6 = 0.0;
    if (yClampGap != 0.0) {
        double d7 = (yClamp >= 0.0 && yClamp < d4) ? yClamp : d4;
        // 1.0E-7F widened to double, matching vanilla's (double) 1.0E-7F
        d6 = (double) c2me_floor(d7 / yClampGap + (double) 1.0E-7f) * yClampGap;
    }

    double fy = d4 - d6;

    int pi  = c2me_perm(perm, i);
    int pj  = c2me_perm(perm, i + 1);
    int k0  = c2me_perm(perm, pi + j);
    int l0  = c2me_perm(perm, pi + j + 1);
    int i1  = c2me_perm(perm, pj + j);
    int j1  = c2me_perm(perm, pj + j + 1);

    double v0 = c2me_grad_dot(c2me_perm(perm, k0 + k),       d3,       fy,       d5);
    double v1 = c2me_grad_dot(c2me_perm(perm, i1 + k),       d3 - 1.0, fy,       d5);
    double v2 = c2me_grad_dot(c2me_perm(perm, l0 + k),       d3,       fy - 1.0, d5);
    double v3 = c2me_grad_dot(c2me_perm(perm, j1 + k),       d3 - 1.0, fy - 1.0, d5);
    double v4 = c2me_grad_dot(c2me_perm(perm, k0 + k + 1),   d3,       fy,       d5 - 1.0);
    double v5 = c2me_grad_dot(c2me_perm(perm, i1 + k + 1),   d3 - 1.0, fy,       d5 - 1.0);
    double v6 = c2me_grad_dot(c2me_perm(perm, l0 + k + 1),   d3,       fy - 1.0, d5 - 1.0);
    double v7 = c2me_grad_dot(c2me_perm(perm, j1 + k + 1),   d3 - 1.0, fy - 1.0, d5 - 1.0);

    double tx = c2me_smoothstep(d3);
    double ty = c2me_smoothstep(d4);
    double tz = c2me_smoothstep(d5);
    return c2me_lerp3(tx, ty, tz, v0, v1, v2, v3, v4, v5, v6, v7);
}

// Mth.lfloor -- 64-bit. wrap() uses this rather than the int version, and the difference is
// real: an int floor overflows once |v| passes ~2^31, which is reachable after the division
// below only for absurd coordinates, but the truncation semantics must match regardless.
static inline long c2me_lfloor(double v) {
    long i = (long) v;
    return v < (double) i ? i - 1L : i;
}

// PerlinNoise.wrap: keeps coordinates in a range where double precision still resolves the
// lattice. Dropping it makes far-out terrain drift out of parity.
static inline double c2me_wrap(double v) {
    return v - (double) c2me_lfloor(v / 3.3554432E7 + 0.5) * 3.3554432E7;
}

// ---------------------------------------------------------------------------------------
// PerlinNoise: sum of octaves.
//
// `octaveMask` marks which octaves exist (vanilla allows holes, where noiseLevels[i] is null).
// `perm` is octaveCount consecutive 256-byte tables; `origins` is 3 doubles per octave;
// `amplitudes` is one double per octave.
// ---------------------------------------------------------------------------------------
static inline double c2me_perlin_noise(__global const uchar* perm,
                                __global const double* origins,
                                __global const double* amplitudes,
                                __global const uchar* octaveMask,
                                int octaveCount,
                                double lowestFreqInputFactor,
                                double lowestFreqValueFactor,
                                double x, double y, double z) {
    double total = 0.0;
    double inputFactor = lowestFreqInputFactor;
    double valueFactor = lowestFreqValueFactor;

    for (int i = 0; i < octaveCount; i++) {
        if (octaveMask[i] != 0) {
            double n = c2me_improved_noise(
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

static inline double c2me_normal_noise(__global const uchar* permA,
                                __global const double* originsA,
                                __global const double* amplitudesA,
                                __global const uchar* maskA,
                                int octavesA,
                                double inputFactorA, double valueFactorA,
                                __global const uchar* permB,
                                __global const double* originsB,
                                __global const double* amplitudesB,
                                __global const uchar* maskB,
                                int octavesB,
                                double inputFactorB, double valueFactorB,
                                double valueFactor,
                                double x, double y, double z) {
    double s = x * C2ME_NORMAL_INPUT_FACTOR;
    double t = y * C2ME_NORMAL_INPUT_FACTOR;
    double u = z * C2ME_NORMAL_INPUT_FACTOR;
    double a = c2me_perlin_noise(permA, originsA, amplitudesA, maskA, octavesA,
                                 inputFactorA, valueFactorA, x, y, z);
    double b = c2me_perlin_noise(permB, originsB, amplitudesB, maskB, octavesB,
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

static inline double c2me_perlin_indexed(__global const int* d, int base,
                                         __global const uchar* perms,
                                         __global const uchar* masks,
                                         __global const double* doubles,
                                         double inputFactor, double valueFactor,
                                         double x, double y, double z) {
    int permOffset       = d[base + 0];
    int originsOffset    = d[base + 1];
    int amplitudesOffset = d[base + 2];
    int maskOffset       = d[base + 3];
    int octaveCount      = d[base + 4];

    double total = 0.0;
    for (int i = 0; i < octaveCount; i++) {
        if (masks[maskOffset + i] != 0) {
            double n = c2me_improved_noise(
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

static inline double c2me_noise_at(int index,
                                   __global const int* desc,
                                   __global const uchar* perms,
                                   __global const uchar* masks,
                                   __global const double* doubles,
                                   double x, double y, double z) {
    int base = index * C2ME_DESC_STRIDE;
    int f = desc[base + 10];
    double inputFactorA = doubles[f + 0];
    double valueFactorA = doubles[f + 1];
    double inputFactorB = doubles[f + 2];
    double valueFactorB = doubles[f + 3];
    double valueFactor  = doubles[f + 4];

    double a = c2me_perlin_indexed(desc, base, perms, masks, doubles,
                                   inputFactorA, valueFactorA, x, y, z);
    double b = c2me_perlin_indexed(desc, base + 5, perms, masks, doubles,
                                   inputFactorB, valueFactorB,
                                   x * C2ME_NORMAL_INPUT_FACTOR,
                                   y * C2ME_NORMAL_INPUT_FACTOR,
                                   z * C2ME_NORMAL_INPUT_FACTOR);
    return (a + b) * valueFactor;
}

// NoiseRouterData.QuantizedSpaghettiRarity. Step functions, so they must be transcribed
// exactly -- an interpolated approximation would change cave shape wholesale.
static inline double c2me_spaghetti_rarity_2d(double v) {
    if (v < -0.75) return 0.5;
    if (v < -0.5)  return 0.75;
    if (v < 0.5)   return 1.0;
    return v < 0.75 ? 2.0 : 3.0;
}

static inline double c2me_spaghetti_rarity_3d(double v) {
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

static inline double c2me_blended_octave(__global const int* d, int base, int octave,
                                         __global const uchar* perms,
                                         __global const uchar* masks,
                                         __global const double* doubles,
                                         double x, double y, double z,
                                         double gap, double clamp_) {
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

static inline double c2me_blended_noise(int index,
                                        __global const int* desc,
                                        __global const uchar* perms,
                                        __global const uchar* masks,
                                        __global const double* doubles,
                                        int bx, int by, int bz) {
    int base = index * C2ME_BLENDED_STRIDE;
    int f = desc[base + 12];
    double xzMultiplier        = doubles[f + 0];
    double yMultiplier         = doubles[f + 1];
    double xzFactor            = doubles[f + 2];
    double yFactor             = doubles[f + 3];
    double smearScaleMultiplier = doubles[f + 4];

    double d0 = (double) bx * xzMultiplier;
    double d1 = (double) by * yMultiplier;
    double d2 = (double) bz * xzMultiplier;
    double d3 = d0 / xzFactor;
    double d4 = d1 / yFactor;
    double d5 = d2 / xzFactor;
    double d6 = yMultiplier * smearScaleMultiplier;
    double d7 = d6 / yFactor;

    double d10 = 0.0;
    double scale = 1.0;
    for (int i = 0; i < 8; i++) {
        d10 += c2me_blended_octave(desc, base + 8, i, perms, masks, doubles,
                                   c2me_wrap(d3 * scale), c2me_wrap(d4 * scale),
                                   c2me_wrap(d5 * scale),
                                   d7 * scale, d4 * scale) / scale;
        scale /= 2.0;
    }

    double blend = (d10 / 10.0 + 1.0) / 2.0;
    bool skipMin = blend >= 1.0;
    bool skipMax = blend <= 0.0;

    double d8 = 0.0;
    double d9 = 0.0;
    scale = 1.0;
    for (int j = 0; j < 16; j++) {
        double d12 = c2me_wrap(d0 * scale);
        double d13 = c2me_wrap(d1 * scale);
        double d14 = c2me_wrap(d2 * scale);
        double d15 = d6 * scale;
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
    double a = d8 / 512.0;
    double b = d9 / 512.0;
    double lerped = blend < 0.0 ? a : (blend > 1.0 ? b : a + blend * (b - a));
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

static inline double c2me_corner_noise_3d(int hash, double x, double y, double z, double falloff) {
    double d1 = falloff - x * x - y * y - z * z;
    if (d1 < 0.0) return 0.0;
    d1 *= d1;
    return d1 * d1 * c2me_grad_dot(hash, x, y, z);
}

static inline double c2me_simplex_2d(__global const int* p, double x, double y) {
    double d0 = (x + y) * C2ME_F2;
    int i = c2me_floor(x + d0);
    int j = c2me_floor(y + d0);
    double d1 = (double)(i + j) * C2ME_G2;
    double d2 = (double) i - d1;
    double d3 = (double) j - d1;
    double d4 = x - d2;
    double d5 = y - d3;

    int k, l;
    if (d4 > d5) { k = 1; l = 0; } else { k = 0; l = 1; }

    double d6 = d4 - (double) k + C2ME_G2;
    double d7 = d5 - (double) l + C2ME_G2;
    double d8 = d4 - 1.0 + 2.0 * C2ME_G2;
    double d9 = d5 - 1.0 + 2.0 * C2ME_G2;

    int i1 = i & 255;
    int j1 = j & 255;
    int k1 = c2me_simplex_perm(p, i1 + c2me_simplex_perm(p, j1)) % 12;
    int l1 = c2me_simplex_perm(p, i1 + k + c2me_simplex_perm(p, j1 + l)) % 12;
    int i2 = c2me_simplex_perm(p, i1 + 1 + c2me_simplex_perm(p, j1 + 1)) % 12;

    double d10 = c2me_corner_noise_3d(k1, d4, d5, 0.0, 0.5);
    double d11 = c2me_corner_noise_3d(l1, d6, d7, 0.0, 0.5);
    double d12 = c2me_corner_noise_3d(i2, d8, d9, 0.0, 0.5);
    return 70.0 * (d10 + d11 + d12);
}

// DensityFunctions.EndIslandDensityFunction.
//
// The 25x25 scan is vanilla's, not an approximation: island placement depends on every cell in
// that window clearing the -0.9 threshold. Integer division and remainder are signed here and
// must stay that way -- Java's / and % truncate toward zero, and so does OpenCL C's, so the
// negative-coordinate behaviour matches without special handling.
static inline double c2me_end_islands(__global const int* p, int blockX, int blockZ) {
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
                    && c2me_simplex_2d(p, (double) k1, (double) l1) < (double) -0.9f) {
                float f1 = fmod(fabs((float) k1) * 3439.0f + fabs((float) l1) * 147.0f, 13.0f) + 9.0f;
                float f2 = (float)(k - i1 * 2);
                float f3 = (float)(l - j1 * 2);
                float f4 = 100.0f - sqrt(f2 * f2 + f3 * f3) * f1;
                f4 = clamp(f4, -100.0f, 80.0f);
                f = fmax(f, f4);
            }
        }
    }
    return ((double) f - 8.0) / 128.0;
}
