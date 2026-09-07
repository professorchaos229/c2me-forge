/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2026 Sebastian Frenz
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

/*
 * The block-state fill: what vanilla's noise step decides per block, decided on the device.
 *
 * Appended after the generated density code, which supplies
 *
 *   c2me_fill_graphs(x, y, z, <tables>, interp, out)   out[0] = final density,
 *                                                       out[1] = vein toggle, with ore veins
 *   c2me_fill_barrier(x, y, z, <tables>, interp, out)  out[0] = the aquifer's barrier noise
 *   c2me_fill_ridged / c2me_fill_gap                   the remaining two vein functions
 *   c2me_fill_corner_graphs(x, y, z, <tables>, -, out) the interpolated functions themselves,
 *                                                      evaluated at one lattice corner
 *
 * The last three are separate functions rather than more slots in the first because vanilla
 * reaches them rarely: the barrier only where two aquifer cells of different levels meet, the
 * vein pair only for a solid block inside the vein Y range that has already passed a random
 * roll. Folding them into the fused root cost a Perlin sample per block of the chunk -- most of
 * a millisecond per chunk of pure waste -- for values almost every block throws away.
 *
 * where interp[] holds the chunk's interpolated density functions already blended for this
 * block. The host bakes the chunk shape and the dimension's settings in as defines, because
 * every chunk of a dimension shares them and the program is built per dimension anyway:
 *
 *   C2ME_FILL_INTERP        interpolated grids per chunk
 *   C2ME_FILL_GRID_SIDE     corner columns along x and z (cells + 1)
 *   C2ME_FILL_GRID_HEIGHT   corner rows along y (cells + 1)
 *   C2ME_FILL_CELL_WIDTH / C2ME_FILL_CELL_HEIGHT
 *   C2ME_FILL_MIN_Y         first block row filled
 *   C2ME_FILL_HEIGHT        rows filled
 *   C2ME_FILL_ROOTS         values c2me_fill_graphs produces
 *   C2ME_FILL_AQUIFERS      1 if the dimension has aquifers
 *   C2ME_FILL_CELLS         aquifer cells per chunk
 *   C2ME_FILL_GRID_SIZE_X / C2ME_FILL_GRID_SIZE_Z   aquifer cell grid extent
 *   C2ME_FILL_SEA_LEVEL, C2ME_FILL_LAVA_CUTOFF (= min(-54, sea level))
 *   C2ME_FILL_FLUID_IS_WATER  1 if the default fluid is water
 *   C2ME_FILL_VEINS         1 if ore veins are on
 *
 * Per chunk the host passes eight ints (block x, block z, the aquifer grid's minimum x, y and
 * z, then how many structure pieces and jigsaw junctions the beardifier holds) and two longs
 * (the ore random's seed halves).
 *
 * The output is one byte per block: the low four bits name a state --
 *   0 default block, 1 air, 2 default fluid, 3 lava, 4 copper ore, 5 raw copper, 6 granite,
 *   7 deepslate iron ore, 8 raw iron, 9 tuff --
 * and bit 4 says the aquifer wants a fluid tick scheduled there.
 *
 * Work items are one per block, column-major (x, then z, then y from the bottom), so a
 * wavefront walks up one column: the branch a block takes -- solid, air, fluid -- changes a
 * few times per column and stays put for long runs, which is what keeps the lanes together.
 */

/*
 * Two kernels, enqueued back to back on one in-order queue.
 *
 * c2me_fill_corners computes the chunk's interpolator corner lattice straight into the buffer
 * c2me_fill_blocks reads, so the grids never travel to the host and back. They used to: a
 * separate program computed them, downloaded 1,225 doubles per graph, and the CPU uploaded the
 * same numbers again for the fill. That round trip also serialised -- the corner program ran on
 * a single command queue that every worker blocked on, and its accumulated dispatch time was
 * close to the whole wall clock.
 */

#define C2ME_FILL_BLOCKS (256 * C2ME_FILL_HEIGHT)
#define C2ME_FILL_GRID_STRIDE (C2ME_FILL_GRID_SIDE * C2ME_FILL_GRID_SIDE * C2ME_FILL_GRID_HEIGHT)

#define C2ME_FILL_DEFAULT 0
#define C2ME_FILL_AIR 1
#define C2ME_FILL_FLUID 2
#define C2ME_FILL_LAVA 3

/* similarity(square(10), square(12)) */
#define C2ME_FILL_FLOWING_SIMILARITY ((C2ME_REAL) (1.0 - 44.0 / 25.0))

static inline int c2me_fill_floordiv(int a, int b) {
    int q = a / b;
    if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
    return q;
}

static inline C2ME_REAL c2me_fill_lerp(C2ME_REAL t, C2ME_REAL a, C2ME_REAL b) {
    return a + t * (b - a);
}

/* Mth.clampedMap: inverse-lerp into [0,1], clamp, then lerp. */
static inline C2ME_REAL c2me_fill_clamped_map(C2ME_REAL v, C2ME_REAL a, C2ME_REAL b,
                                              C2ME_REAL c, C2ME_REAL d) {
    C2ME_REAL t = (v - a) / (b - a);
    if (t < (C2ME_REAL) 0) return c;
    if (t > (C2ME_REAL) 1) return d;
    return c + t * (d - c);
}

static inline C2ME_REAL c2me_fill_similarity(int a, int b) {
    return (C2ME_REAL) 1.0 - (C2ME_REAL) abs(b - a) / (C2ME_REAL) 25.0;
}

/* --- aquifer cells --------------------------------------------------------------------- */

static inline int c2me_fill_cell_level(int packed) {
    return packed >> 3;
}

static inline int c2me_fill_cell_identity(int packed) {
    return (packed >> 1) & 3;
}

static inline int c2me_fill_cell_type(int packed) {
    return packed & 1;
}

/* FluidStatus.at(y): below the level it is the cell's fluid, above it air. */
static inline int c2me_fill_cell_at(int packed, int y) {
    if (y < c2me_fill_cell_level(packed)) {
        return c2me_fill_cell_type(packed) ? C2ME_FILL_LAVA : C2ME_FILL_FLUID;
    }
    return C2ME_FILL_AIR;
}

/*
 * The optimised aquifer compares statuses by identity: two cells are "equal" only when both
 * hold the same shared object from the global picker. A status computed for a cell is its own
 * object, equal to nothing else.
 */
static inline int c2me_fill_cell_same(int packedA, int indexA, int packedB, int indexB) {
    int ia = c2me_fill_cell_identity(packedA);
    int ib = c2me_fill_cell_identity(packedB);
    if (ia == 0 || ib == 0) return indexA == indexB;
    return ia == ib;
}

static inline int c2me_fill_is_water(int state) {
#if C2ME_FILL_FLUID_IS_WATER
    return state == C2ME_FILL_FLUID;
#else
    return 0;
#endif
}

static inline C2ME_REAL c2me_fill_q(int y, C2ME_REAL d, C2ME_REAL j) {
    C2ME_REAL e = (C2ME_REAL) y + (C2ME_REAL) 0.5 - d;
    C2ME_REAL f = j / (C2ME_REAL) 2.0;
    C2ME_REAL o = f - fabs(e);
    C2ME_REAL q;
    if (e > (C2ME_REAL) 0) {
        q = o > (C2ME_REAL) 0 ? o / (C2ME_REAL) 1.5 : o / (C2ME_REAL) 2.5;
    } else {
        C2ME_REAL p = (C2ME_REAL) 3.0 + o;
        q = p > (C2ME_REAL) 0 ? p / (C2ME_REAL) 3.0 : p / (C2ME_REAL) 10.0;
    }
    return q;
}

/* --- the structure beardifier ------------------------------------------------------------
 *
 * Structure pieces flatten and bury the terrain around themselves, and vanilla adds that
 * contribution to the final density of every block of a chunk any piece reaches into. Those
 * chunks used to stay on the CPU entirely; here the piece list is uploaded per chunk and the
 * same sum is computed per block, which is what lets a chunk with structures take this path.
 *
 * Everything below is in double regardless of the kernel's working precision. The shape of the
 * contribution comes from Mth.fastInvSqrt, a bit-level Newton step whose result is not the
 * correctly rounded reciprocal square root -- reproducing it needs the same bits, and its error
 * is large enough (about 1 part in 1000) that a float would not land on the same block boundary.
 */

static inline double c2me_fill_fast_inv_sqrt(double v) {
    double scaled = 0.5 * v;   /* "half" is a type name in OpenCL C */
    long i = as_long(v);
    i = 6910469410427058090L - (i >> 1);
    v = as_double(i);
    return v * (1.5 - scaled * v * v);
}

/*
 * The bury falloff, as C2ME computes it -- which is NOT vanilla's.
 *
 * Vanilla measures the distance with the vertical component halved,
 * Mth.length(dx, dy / 2, dz); c2me-opts-worldgen-vanilla's optimised beardifier overwrites
 * getBuryContribution with a plain sqrt(dx^2 + dy^2 + dz^2), so a buried structure's influence
 * reaches half as far up and down. That difference is the CPU path's behaviour, and the CPU
 * path is what this kernel has to agree with -- copying vanilla's formula here instead put
 * stone where the game puts air, which is how the discrepancy was found.
 */
static inline double c2me_fill_bury_contribution(int dx, int dy, int dz) {
    double d = sqrt((double) (dx * dx + dy * dy + dz * dz));
    if (d > 6.0) return 0.0;
    return 1.0 - d / 6.0;
}

static inline double c2me_fill_beard_contribution(__global const float* kern,
                                                  int dx, int dy, int dz, int groundY) {
    int i = dx + 12;
    int j = dy + 12;
    int k = dz + 12;
    if (i < 0 || i >= 24 || j < 0 || j >= 24 || k < 0 || k >= 24) return 0.0;
    double d0 = (double) groundY + 0.5;
    double d1 = (double) dx * (double) dx + d0 * d0 + (double) dz * (double) dz;
    double d2 = -d0 * c2me_fill_fast_inv_sqrt(d1 / 2.0) / 2.0;
    return d2 * (double) kern[k * 24 * 24 + i * 24 + j];
}

/*
 * The pieces and junctions of one chunk, in the order vanilla walks them: the sum is
 * floating point, so the order is part of the answer.
 */
static inline double c2me_fill_beardify(__global const int* data, int pieces, int junctions,
                                        __global const float* kern, int x, int y, int z) {
    double total = 0.0;
    for (int n = 0; n < pieces; n++) {
        __global const int* b = data + n * 8;
        int minX = b[0], minY = b[1], minZ = b[2];
        int maxX = b[3], maxY = b[4], maxZ = b[5];
        int adjust = b[6], delta = b[7];
        int i1 = max(0, max(minX - x, x - maxX));
        int j1 = max(0, max(minZ - z, z - maxZ));
        int k1 = minY + delta;
        int l1 = y - k1;
        int i2;
        if (adjust == 0) i2 = 0;
        else if (adjust == 3) i2 = max(0, max(k1 - y, y - maxY));
        else i2 = l1;
        double d1;
        if (adjust == 0) d1 = 0.0;
        else if (adjust == 1) d1 = c2me_fill_bury_contribution(i1, i2, j1);
        else d1 = c2me_fill_beard_contribution(kern, i1, i2, j1, l1) * 0.8;
        total += d1;
    }
    __global const int* j = data + C2ME_FILL_MAX_PIECES * 8;
    for (int n = 0; n < junctions; n++) {
        int dx = x - j[n * 3];
        int dy = y - j[n * 3 + 1];
        int dz = z - j[n * 3 + 2];
        total += c2me_fill_beard_contribution(kern, dx, dy, dz, dy) * 0.4;
    }
    return total;
}

/* --- ore vein random: Xoroshiro128++ seeded per position ------------------------------- */

static inline ulong c2me_fill_xoro_next(ulong* lo, ulong* hi) {
    ulong i = *lo;
    ulong j = *hi;
    ulong k = rotate(i + j, (ulong) 17) + i;
    j ^= i;
    *lo = rotate(i, (ulong) 49) ^ j ^ (j << 21);
    *hi = rotate(j, (ulong) 28);
    return k;
}

static inline float c2me_fill_xoro_float(ulong* lo, ulong* hi) {
    return (float) (c2me_fill_xoro_next(lo, hi) >> 40) * 5.9604645e-8f;
}

/*
 * Mth.getSeed: the coordinate hash vanilla seeds a positional random with. Not the packed
 * block position -- that mistake put the same first draw in every block of a column. The int
 * multiply wraps in 32 bits before it is widened, and the 64-bit products wrap too, so both
 * go through unsigned arithmetic where C would call the overflow undefined.
 */
static inline long c2me_fill_getseed(int x, int y, int z) {
    long i = (long) (int) ((uint) x * 3129871u) ^ ((long) z * 116129781L) ^ (long) y;
    ulong u = (ulong) i;
    u = u * u * 42317861UL + u * 11UL;
    return ((long) u) >> 16;
}

#if C2ME_FILL_DEVICE_CELLS
/* --- aquifer cells, computed on the device ---------------------------------------------- */

/*
 * Vanilla places one aquifer cell per 16 x 12 x 16 block region, at a random point inside it,
 * and decides the fluid level and type at that point from the terrain surface around it: the
 * preliminary surface level at thirteen columns spaced a chunk apart, then the floodedness,
 * spread and lava noises. The host used to compute all of that per chunk -- through a
 * cross-chunk cache, because a cell is shared by every chunk within three -- and upload the
 * result. Now three kernels do it here, in the same layout the fill reads:
 *
 *   c2me_fill_cells_lookup   one work item per cell: the cell's random point, and either its
 *                            status out of the device-side table or a mark that it is pending
 *   c2me_fill_cells_walk     one work item per (pending cell, column, row): one evaluation of
 *                            the initial density, folded into the column's surface level by
 *                            atomic max
 *   c2me_fill_cells_finish   one work item per pending cell: vanilla's computeFluid over the
 *                            thirteen levels, then the status into the cell and the table
 *
 * The shape matters more than the arithmetic. Vanilla walks each column from the top and
 * stops at the first row that clears the threshold, and on a CPU that is the cheap way. On
 * a GPU one lane chaining a hundred dependent evaluations of a large graph is a hundred times
 * slower than a CPU core doing the same, and thirteen such walks in sequence per cell made a
 * dispatch take most of a second. Evaluating every row of every column as its own work item
 * turns the same work into the wide, shallow kind the device is built for: the first row from
 * the top to clear the threshold is simply the highest row that does.
 *
 * The table is a hash of 64-bit entries, key above value, written with plain stores: an entry
 * is a pure function of its key, so two work items racing to write the same slot write the same
 * bits, and a collision between keys is eviction. Zero is the empty entry, which the key's +1
 * guarantees no real entry equals. A cell is asked for by every chunk and height query within
 * three chunks of it; the first pays for the rest.
 *
 * Each cell is four ints: block x, y, z of the cell's random point, and a packed status --
 * fluid level << 3, an identity in bits 1-2, and the type in bit 0 (1 for lava). The identity
 * says which of vanilla's three status objects the cell holds: 1 the global water status, 2
 * the global lava status, 0 one computed for this cell. The fill compares cells by identity
 * where vanilla compares status objects by reference.
 *
 * Needs the generated functions
 *   c2me_fill_initial_density   initial density without jaggedness (the surface walk)
 *   c2me_fill_floodedness / c2me_fill_spread / c2me_fill_lava
 *   c2me_fill_erosion / c2me_fill_depth   (the deep dark test)
 * and the aquifer random's seed halves in seeds[2] and seeds[3].
 */

#define C2ME_FILL_CELL_OFFSETS 13

/* A cell's status slot while its walks are in flight; no real status packs to this. */
#define C2ME_FILL_CELL_PENDING 0x7FFFFFFF

/* Xoroshiro nextInt(bound), as XoroshiroRandomSource spells it: a 32-bit draw scaled by the
   bound, rejecting the draws that would bias the result. */
static inline int c2me_fill_xoro_nextint(ulong* lo, ulong* hi, int bound) {
    ulong i = c2me_fill_xoro_next(lo, hi) & 0xFFFFFFFFUL;
    ulong j = i * (ulong) bound;
    ulong k = j & 0xFFFFFFFFUL;
    if (k < (ulong) bound) {
        uint l = ((uint) (-bound)) % (uint) bound;
        while (k < (ulong) l) {
            i = c2me_fill_xoro_next(lo, hi) & 0xFFFFFFFFUL;
            j = i * (ulong) bound;
            k = j & 0xFFFFFFFFUL;
        }
    }
    return (int) (j >> 32);
}

/* The random point of a cell: the positional random at the cell's grid coordinates draws the
   three offsets in x, y, z order. */
static inline void c2me_fill_cell_point(int gx, int gy, int gz, __global const long* seeds,
                                        int* x, int* y, int* z) {
    ulong lo = (ulong) seeds[2] ^ (ulong) c2me_fill_getseed(gx, gy, gz);
    ulong hi = (ulong) seeds[3];
    if ((lo | hi) == 0UL) {
        lo = 0x9E3779B97F4A7C15UL;
        hi = 0x6A09E667F3BCC909UL;
    }
    int r0 = c2me_fill_xoro_nextint(&lo, &hi, 10);
    int r1 = c2me_fill_xoro_nextint(&lo, &hi, 9);
    int r2 = c2me_fill_xoro_nextint(&lo, &hi, 10);
    *x = gx * 16 + r0;
    *y = gy * 12 + r1;
    *z = gz * 16 + r2;
}

/* Which cell of chunk m a cell index names, in the fill's own index order: x fastest, then z,
   then y, from the grid origin in params. */
static inline void c2me_fill_cell_grid(__global const int* p, int ci, int* gx, int* gy, int* gz) {
    int x = ci % C2ME_FILL_GRID_SIZE_X;
    int t = ci / C2ME_FILL_GRID_SIZE_X;
    int z = t % C2ME_FILL_GRID_SIZE_Z;
    int y = t / C2ME_FILL_GRID_SIZE_Z;
    *gx = p[2] + x;
    *gy = p[3] + y;
    *gz = p[4] + z;
}

__constant int c2me_fill_cell_offsets[C2ME_FILL_CELL_OFFSETS][2] = {
    {0, 0}, {-2, -1}, {-1, -1}, {0, -1}, {1, -1}, {-3, 0}, {-2, 0}, {-1, 0}, {1, 0},
    {-2, 1}, {-1, 1}, {0, 1}, {1, 1}
};

#define C2ME_FILL_TABLES noiseDesc, noisePerms, noiseMasks, noiseDoubles, \
        blendDesc, blendPerms, blendMasks, blendDoubles, simplexPerm

static inline double c2me_fill_inverse_lerp(double v, double a, double b) {
    return (v - a) / (b - a);
}

static inline double c2me_fill_dlerp(double t, double a, double b) {
    return a + t * (b - a);
}

static inline double c2me_fill_clamped_lerp(double a, double b, double t) {
    if (t < 0.0) return a;
    if (t > 1.0) return b;
    return c2me_fill_dlerp(t, a, b);
}

static inline double c2me_fill_map(double v, double a0, double a1, double b0, double b1) {
    return c2me_fill_dlerp(c2me_fill_inverse_lerp(v, a0, a1), b0, b1);
}

/* Grid coordinates to a 45-bit key, plus one so that no key is zero. */
static inline ulong c2me_fill_cell_key(int gx, int gy, int gz) {
    ulong kx = (ulong) ((uint) (gx + (1 << 17)) & 0x3FFFFu);
    ulong kz = (ulong) ((uint) (gz + (1 << 17)) & 0x3FFFFu);
    ulong ky = (ulong) ((uint) (gy + (1 << 8)) & 0x1FFu);
    return ((kx << 27) | (kz << 9) | ky) + 1UL;
}

static inline uint c2me_fill_cell_slot(ulong key) {
    ulong h = key * 0x9E3779B97F4A7C15UL;
    h ^= h >> 32;
    h *= 0xBF58476D1CE4E5B9UL;
    h ^= h >> 29;
    return (uint) h & (uint) C2ME_FILL_CELL_CACHE_MASK;
}

/* Vanilla's computeFluid for one cell point over its thirteen surface levels, with the global
   picker inlined: below the lava cutoff it answers the lava status (level -54), otherwise the
   water status at sea level. A level of INT_MIN is a column with no surface, which vanilla
   reports as INT_MAX. */
static inline int c2me_fill_cell_decide(int x, int y, int z, __global const int* lv,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm) {
    int globalLava = y < C2ME_FILL_LAVA_CUTOFF;
    int level = globalLava ? -54 : C2ME_FILL_SEA_LEVEL;
    int type = globalLava ? 1 : 0;
    int identity = globalLava ? 2 : 1;
    int minSurface = INT_MAX;
    int above = y + 12;
    int below = y - 12;
    int flag = 0;
    int decided = 0;
    for (int o = 0; o < C2ME_FILL_CELL_OFFSETS; o++) {
        int sampleY = lv[o];
        if (sampleY == INT_MIN) sampleY = INT_MAX;
        /* Java wraps here when there is no surface, and so must this. */
        int k1 = (int) ((uint) sampleY + 8u);
        int same = o == 0;
        if (same && below > k1) {
            decided = 1;
            break;
        }
        int flag2 = above > k1;
        if (flag2 || same) {
            int sampleLava = k1 < C2ME_FILL_LAVA_CUTOFF;
            int sampleLevel = sampleLava ? -54 : C2ME_FILL_SEA_LEVEL;
            if (k1 < sampleLevel) {
                if (same) flag = 1;
                if (flag2) {
                    level = sampleLevel;
                    type = sampleLava ? 1 : 0;
                    identity = sampleLava ? 2 : 1;
                    decided = 1;
                    break;
                }
            }
        }
        minSurface = min(minSurface, sampleY);
    }
    if (!decided) {
        C2ME_REAL unused[1];
        unused[0] = (C2ME_REAL) 0;
        C2ME_REAL out[1];
        /* computeSurfaceLevel */
        double d0, d1;
        c2me_fill_erosion(x, y, z, C2ME_FILL_TABLES, unused, out);
        double erosion = (double) out[0];
        c2me_fill_depth(x, y, z, C2ME_FILL_TABLES, unused, out);
        double depth = (double) out[0];
        if (erosion < (double) -0.225f && depth > (double) 0.9f) {
            d0 = -1.0;
            d1 = -1.0;
        } else {
            int i = minSurface + 8 - y;
            double d2 = flag
                    ? c2me_fill_clamped_lerp(1.0, 0.0, c2me_fill_inverse_lerp((double) i, 0.0, 64.0))
                    : 0.0;
            c2me_fill_floodedness(x, y, z, C2ME_FILL_TABLES, unused, out);
            double d3 = (double) out[0];
            if (d3 < -1.0) d3 = -1.0;
            if (d3 > 1.0) d3 = 1.0;
            double d4 = c2me_fill_map(d2, 1.0, 0.0, -0.3, 0.8);
            double d5 = c2me_fill_map(d2, 1.0, 0.0, -0.8, 0.4);
            d0 = d3 - d5;
            d1 = d3 - d4;
        }
        int surface;
        if (d1 > 0.0) {
            surface = level;
        } else if (d0 > 0.0) {
            /* computeRandomizedFluidSurfaceLevel */
            int k = c2me_fill_floordiv(x, 16);
            int l = c2me_fill_floordiv(y, 40);
            int i1 = c2me_fill_floordiv(z, 16);
            int j1 = l * 40 + 20;
            c2me_fill_spread(k, l, i1, C2ME_FILL_TABLES, unused, out);
            double spread = (double) out[0] * 10.0;
            int l1 = (int) floor(spread / 3.0) * 3;
            surface = min(minSurface, j1 + l1);
        } else {
            surface = C2ME_FILL_WAY_BELOW_MIN_Y;
        }
        /* computeFluidType */
        int fluidType = type;
        if (surface <= -10 && surface != C2ME_FILL_WAY_BELOW_MIN_Y && type != 1) {
            int k = c2me_fill_floordiv(x, 64);
            int l = c2me_fill_floordiv(y, 40);
            int i1 = c2me_fill_floordiv(z, 64);
            c2me_fill_lava(k, l, i1, C2ME_FILL_TABLES, unused, out);
            if (fabs((double) out[0]) > 0.3) fluidType = 1;
        }
        level = surface;
        type = fluidType;
        identity = 0;
    }
    return (level << 3) | (identity << 1) | type;
}

__kernel void c2me_fill_cells_lookup(
        const int members,
        __global const int* params,
        __global const long* seeds,
        __global const ulong* cache,
        __global int* cells,
        __global int* levels) {
    int gid = get_global_id(0);
    int m = gid / C2ME_FILL_CELLS;
    if (m >= members) return;
    int ci = gid - m * C2ME_FILL_CELLS;
    __global const int* p = params + m * 8;
    int gx, gy, gz;
    c2me_fill_cell_grid(p, ci, &gx, &gy, &gz);
    int x, y, z;
    c2me_fill_cell_point(gx, gy, gz, seeds, &x, &y, &z);
    __global int* c = cells + (size_t) gid * 4;
    c[0] = x;
    c[1] = y;
    c[2] = z;
    ulong key = c2me_fill_cell_key(gx, gy, gz);
    ulong entry = cache[c2me_fill_cell_slot(key)];
    if ((entry >> 19) == key) {
        uint v = (uint) (entry & 0x7FFFFUL);
        int level = (int) (v >> 3) + C2ME_FILL_WAY_BELOW_MIN_Y;
        c[3] = (level << 3) | (int) (v & 7u);
    } else {
        c[3] = C2ME_FILL_CELL_PENDING;
        __global int* lv = levels + (size_t) gid * C2ME_FILL_CELL_OFFSETS;
        for (int o = 0; o < C2ME_FILL_CELL_OFFSETS; o++) lv[o] = INT_MIN;
    }
}

/*
 * The initial density is mostly a function of the column: its continents, erosion and ridge
 * noises and the splines over them sit under flat_cache markers, which vanilla evaluates once
 * per quart column at y = 0. A work item per row would evaluate all of that 97 times per
 * column. So the host lifts every flat-cached sub-graph out of the walk graph into a separate
 * "column" function, numbered in the order they are met, and the walk graph reads slot k where
 * the sub-graph stood -- through the same interp array the fill uses for its corner blends.
 * This kernel runs the column function once per (pending cell, column) and stores the values;
 * the walk then costs each row only the arithmetic that actually depends on y.
 *
 * A flat cache can sit inside another's sub-graph; the inner one is met first and takes the
 * lower slot, and the column function reads earlier slots through the very array it writes --
 * the same private array is passed as both its input and its output.
 */
#if C2ME_FILL_WALK_COLUMN_VALUES > 0
__kernel void c2me_fill_cells_prelude(
        const int members,
        __global const int* params,
        __global const long* seeds,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global const int* cells,
        __global C2ME_REAL* colvals) {
    int gid = get_global_id(0);
    int cell = gid / C2ME_FILL_CELL_OFFSETS;
    if (cell >= members * C2ME_FILL_CELLS) return;
    __global const int* c = cells + (size_t) cell * 4;
    if (c[3] != C2ME_FILL_CELL_PENDING) return;
    int o = gid - cell * C2ME_FILL_CELL_OFFSETS;
    int qx = ((c[0] + c2me_fill_cell_offsets[o][0] * 16) >> 2) << 2;
    int qz = ((c[2] + c2me_fill_cell_offsets[o][1] * 16) >> 2) << 2;
    C2ME_REAL col[C2ME_FILL_WALK_COLUMN_VALUES];
    for (int k = 0; k < C2ME_FILL_WALK_COLUMN_VALUES; k++) col[k] = (C2ME_REAL) 0;
    c2me_fill_initial_density_column(qx, 0, qz, C2ME_FILL_TABLES, col, col);
    __global C2ME_REAL* dst = colvals + (size_t) gid * C2ME_FILL_WALK_COLUMN_VALUES;
    for (int k = 0; k < C2ME_FILL_WALK_COLUMN_VALUES; k++) dst[k] = col[k];
}
#endif

__kernel void c2me_fill_cells_walk(
        const int members,
        __global const int* params,
        __global const long* seeds,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global const int* cells,
        __global const C2ME_REAL* colvals,
        __global int* levels) {
    int gid = get_global_id(0);
    int cell = gid / C2ME_FILL_CELL_OFFSETS;
    if (cell >= members * C2ME_FILL_CELLS) return;
    __global const int* c = cells + (size_t) cell * 4;
    if (c[3] != C2ME_FILL_CELL_PENDING) return;
    int o = gid - cell * C2ME_FILL_CELL_OFFSETS;
    /* The column is quart-aligned, as NoiseChunk.preliminarySurfaceLevel aligns it; the rows
       run from one row above the noise range down to its floor in cell-height steps, and the
       walk stops at the first over the threshold, as vanilla's does. One work item per column
       rather than per row: most columns find their surface within a few rows of the top, and
       a row-per-item dispatch paid for every row of every column. */
    int qx = ((c[0] + c2me_fill_cell_offsets[o][0] * 16) >> 2) << 2;
    int qz = ((c[2] + c2me_fill_cell_offsets[o][1] * 16) >> 2) << 2;
    C2ME_REAL out[1];
#if C2ME_FILL_WALK_COLUMN_VALUES > 0
    C2ME_REAL col[C2ME_FILL_WALK_COLUMN_VALUES];
    __global const C2ME_REAL* src = colvals
            + ((size_t) cell * C2ME_FILL_CELL_OFFSETS + o) * C2ME_FILL_WALK_COLUMN_VALUES;
    for (int k = 0; k < C2ME_FILL_WALK_COLUMN_VALUES; k++) col[k] = src[k];
#else
    C2ME_REAL col[1];
    col[0] = (C2ME_REAL) 0;
#endif
    int level = INT_MIN;
    for (int r = 0; r < C2ME_FILL_WALK_ROWS; r++) {
        int wy = C2ME_FILL_NOISE_MIN_Y + C2ME_FILL_NOISE_HEIGHT - r * C2ME_FILL_CELL_HEIGHT;
        if (wy < C2ME_FILL_NOISE_MIN_Y) break;
        c2me_fill_initial_density(qx, wy, qz, C2ME_FILL_TABLES, col, out);
        if (out[0] > (C2ME_REAL) 0.390625) {
            level = wy;
            break;
        }
    }
    levels[(size_t) cell * C2ME_FILL_CELL_OFFSETS + o] = level;
}

__kernel void c2me_fill_cells_finish(
        const int members,
        __global const int* params,
        __global const long* seeds,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global ulong* cache,
        __global int* cells,
        __global const int* levels) {
    int gid = get_global_id(0);
    int m = gid / C2ME_FILL_CELLS;
    if (m >= members) return;
    __global int* c = cells + (size_t) gid * 4;
    if (c[3] != C2ME_FILL_CELL_PENDING) return;
    int ci = gid - m * C2ME_FILL_CELLS;
    __global const int* p = params + m * 8;
    int gx, gy, gz;
    c2me_fill_cell_grid(p, ci, &gx, &gy, &gz);
    int packed = c2me_fill_cell_decide(c[0], c[1], c[2],
            levels + (size_t) gid * C2ME_FILL_CELL_OFFSETS, C2ME_FILL_TABLES);
    c[3] = packed;
    ulong key = c2me_fill_cell_key(gx, gy, gz);
    uint v = ((uint) ((packed >> 3) - C2ME_FILL_WAY_BELOW_MIN_Y) << 3) | (uint) (packed & 7);
    cache[c2me_fill_cell_slot(key)] = (key << 19) | (ulong) v;
}

#undef C2ME_FILL_TABLES

#endif /* C2ME_FILL_DEVICE_CELLS */

/*
 * What the aquifer makes of a block whose density is not positive: air, the default
 * fluid, lava, or -- where the pressure between neighbouring cells pushes the density
 * back over zero -- the default block after all. Shared by the chunk fill and the height
 * queries, so the two cannot disagree. Also says whether a fluid tick is wanted there.
 */
static inline int c2me_fill_aquifer_state(int x, int y, int z, C2ME_REAL density,
        const C2ME_REAL* interp, __global const int* chunkCells, __global const int* p,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        int* updateOut) {
    int state = C2ME_FILL_DEFAULT;
    int update = 0;
#define C2ME_FILL_CALL(fn, dst) fn(x, y, z, \
        noiseDesc, noisePerms, noiseMasks, noiseDoubles, \
        blendDesc, blendPerms, blendMasks, blendDoubles, \
        simplexPerm, interp, dst)
#if C2ME_FILL_AQUIFERS
    if (density <= (C2ME_REAL) 0) {
        if (y < C2ME_FILL_LAVA_CUTOFF) {
            /* The global picker says lava down here, and lava it is. */
            state = C2ME_FILL_LAVA;
        } else {
            /* The nearest aquifer cells of the twelve around the block, ordered exactly as the
               optimised CPU aquifer orders them: each candidate is packed as
               (distance << 20 | rank << 16 | cell index) and the four smallest are kept, so a
               tie in distance is broken by rank -- the candidate numbering the CPU uses, which
               runs down from twelve in its own y-outer, z-middle, x-inner order. Distances stay
               below 2^11 here, so the shift cannot overflow. */
            int gx0 = c2me_fill_floordiv(x - 5, 16);
            int gy0 = c2me_fill_floordiv(y + 1, 12);
            int gz0 = c2me_fill_floordiv(z - 5, 16);
            int A = INT_MAX, B = INT_MAX, C = INT_MAX, D = INT_MAX;
            int rank = 12;
            for (int oy = -1; oy <= 1; oy++) {
                for (int oz = 0; oz <= 1; oz++) {
                    int gy = gy0 + oy, gz = gz0 + oz;
                    int base = ((gy - p[3]) * C2ME_FILL_GRID_SIZE_Z + (gz - p[4]))
                            * C2ME_FILL_GRID_SIZE_X + (gx0 - p[2]);
                    for (int ox = 0; ox <= 1; ox++) {
                        int ci = base + ox;
                        __global const int* c = chunkCells + ci * 4;
                        int ddx = c[0] - x, ddy = c[1] - y, ddz = c[2] - z;
                        int dist = ddx * ddx + ddy * ddy + ddz * ddz;
                        int packed = (dist << 20) | ((rank - 1 - ox) << 16) | ci;
                        if (packed <= C) {
                            int n1 = max(A, packed); A = min(A, packed);
                            int n2 = max(B, n1); B = min(B, n1);
                            int n3 = max(C, n2); C = min(C, n2);
                            D = min(D, n3);
                        }
                    }
                    rank -= 2;
                }
            }
            int d1 = A >> 20, d2 = B >> 20, d3 = C >> 20, d4 = D >> 20;
            int c1 = A & 0xFFFF, c2 = B & 0xFFFF, c3 = C & 0xFFFF, c4 = D & 0xFFFF;
            int p1 = chunkCells[c1 * 4 + 3];
            int p2 = chunkCells[c2 * 4 + 3];
            C2ME_REAL sim12 = c2me_fill_similarity(d1, d2);
            state = c2me_fill_cell_at(p1, y);
            if (sim12 <= (C2ME_REAL) 0) {
                update = sim12 >= C2ME_FILL_FLOWING_SIMILARITY
                        && !c2me_fill_cell_same(p1, c1, p2, c2);
            } else if (c2me_fill_is_water(state) && (y - 1) < C2ME_FILL_LAVA_CUTOFF) {
                update = 1;
            } else {
                /* Pressure between the nearest cells, sharing one barrier-noise sample. */
                C2ME_REAL barrier = (C2ME_REAL) 0;
                int haveBarrier = 0;
                int pressureIdx = 0;
                int solid = 0;
                int pa[3], pb[3], ia[3], ib[3];
                C2ME_REAL scale[3];
                int p3 = chunkCells[c3 * 4 + 3];
                C2ME_REAL sim13 = c2me_fill_similarity(d1, d3);
                C2ME_REAL sim23 = c2me_fill_similarity(d2, d3);
                pa[0] = p1; ia[0] = c1; pb[0] = p2; ib[0] = c2; scale[0] = sim12;
                pa[1] = p1; ia[1] = c1; pb[1] = p3; ib[1] = c3; scale[1] = sim12 * sim13;
                pa[2] = p2; ia[2] = c2; pb[2] = p3; ib[2] = c3; scale[2] = sim12 * sim23;
                int enabled[3];
                enabled[0] = 1;
                enabled[1] = sim13 > (C2ME_REAL) 0;
                enabled[2] = sim23 > (C2ME_REAL) 0;
                for (pressureIdx = 0; pressureIdx < 3 && !solid; pressureIdx++) {
                    if (!enabled[pressureIdx]) continue;
                    int ea = c2me_fill_cell_at(pa[pressureIdx], y);
                    int eb = c2me_fill_cell_at(pb[pressureIdx], y);
                    C2ME_REAL pressure;
                    if ((ea != C2ME_FILL_LAVA || !c2me_fill_is_water(eb))
                            && (!c2me_fill_is_water(ea) || eb != C2ME_FILL_LAVA)) {
                        int la = c2me_fill_cell_level(pa[pressureIdx]);
                        int lb = c2me_fill_cell_level(pb[pressureIdx]);
                        int diff = abs(la - lb);
                        if (diff == 0) {
                            pressure = (C2ME_REAL) 0;
                        } else {
                            C2ME_REAL mid = (C2ME_REAL) 0.5 * (C2ME_REAL) (la + lb);
                            C2ME_REAL q = c2me_fill_q(y, mid, (C2ME_REAL) diff);
                            C2ME_REAL r;
                            if (!(q < (C2ME_REAL) -2.0) && !(q > (C2ME_REAL) 2.0)) {
                                if (!haveBarrier) {
                                    C2ME_REAL bout[1];
                                    C2ME_FILL_CALL(c2me_fill_barrier, bout);
                                    barrier = bout[0];
                                    haveBarrier = 1;
                                }
                                r = barrier;
                            } else {
                                r = (C2ME_REAL) 0;
                            }
                            pressure = (C2ME_REAL) 2.0 * (r + q);
                        }
                    } else {
                        pressure = (C2ME_REAL) 2.0;
                    }
                    if (density + scale[pressureIdx] * pressure > (C2ME_REAL) 0) solid = 1;
                }
                if (solid) {
                    state = C2ME_FILL_DEFAULT;
                    update = 0;
                } else {
                    int differ12 = !c2me_fill_cell_same(p1, c1, p2, c2);
                    int differ23 = sim23 >= C2ME_FILL_FLOWING_SIMILARITY
                            && !c2me_fill_cell_same(p2, c2, p3, c3);
                    int differ13 = sim13 >= C2ME_FILL_FLOWING_SIMILARITY
                            && !c2me_fill_cell_same(p1, c1, p3, c3);
                    if (!differ12 && !differ23 && !differ13) {
                        int p4 = chunkCells[c4 * 4 + 3];
                        update = sim13 >= C2ME_FILL_FLOWING_SIMILARITY
                                && c2me_fill_similarity(d1, d4) >= C2ME_FILL_FLOWING_SIMILARITY
                                && !c2me_fill_cell_same(p1, c1, p4, c4);
                    } else {
                        update = 1;
                    }
                }
            }
        }
    }
#else
    if (density <= (C2ME_REAL) 0) {
        if (y < C2ME_FILL_LAVA_CUTOFF) state = C2ME_FILL_LAVA;
        else state = y < C2ME_FILL_SEA_LEVEL ? C2ME_FILL_FLUID : C2ME_FILL_AIR;
    }
#endif
#undef C2ME_FILL_CALL
    *updateOut = update;
    return state;
}

/* --- biomes ------------------------------------------------------------------------------ */

/*
 * The biome step samples six climate functions of the router at every quart position of the
 * chunk -- 4 x 4 columns by 96 rows -- and finds the biome whose parameter box is nearest in
 * the six-dimensional climate space. Vanilla walks an R-tree for the search; here every quart
 * is a work item that tests every entry of the table, which at a few hundred entries is fewer
 * operations than one noise sample and lets the whole chunk go at once.
 *
 * Five of the six functions are flat-cached in vanilla's router, so they depend on the quart
 * column alone; they are hoisted into c2me_fill_climate_column and computed by the prelude
 * once per column. Depth depends on the row.
 *
 * The climate values are quantised as Climate.target does -- (long)(value * 10000) in single
 * precision -- and a table entry is thirteen longs: min and max of each of the six parameters,
 * then the offset; the fitness is the sum of squared distances to the ranges plus the squared
 * offset, in 64-bit integers, and the lowest wins with the earliest entry breaking a tie. The
 * host passes the table with the number of entries, and a chunk's result is one int per quart:
 * the index of its biome in the table, indexed (row * 16 + column x * 4 + column z).
 */

#define C2ME_FILL_QUARTS (16 * C2ME_FILL_QUART_ROWS)
#define C2ME_FILL_BIOME_ENTRY 16

#if C2ME_FILL_BIOMES

#if C2ME_FILL_CLIMATE_COLUMN_VALUES > 0
__kernel void c2me_fill_climate_prelude(
        const int members,
        __global const int* params,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global C2ME_REAL* climCols) {
    int gid = get_global_id(0);
    int m = gid / 16;
    if (m >= members) return;
    int qc = gid - m * 16;
    __global const int* p = params + m * 8;
    int x = p[0] + (qc >> 2) * 4;
    int z = p[1] + (qc & 3) * 4;
    C2ME_REAL col[C2ME_FILL_CLIMATE_COLUMN_VALUES];
    for (int k = 0; k < C2ME_FILL_CLIMATE_COLUMN_VALUES; k++) col[k] = (C2ME_REAL) 0;
    c2me_fill_climate_column(x, 0, z,
                             noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                             blendDesc, blendPerms, blendMasks, blendDoubles,
                             simplexPerm, col, col);
    __global C2ME_REAL* dst = climCols + (size_t) gid * C2ME_FILL_CLIMATE_COLUMN_VALUES;
    for (int k = 0; k < C2ME_FILL_CLIMATE_COLUMN_VALUES; k++) dst[k] = col[k];
}
#endif

static inline long c2me_fill_quantize(C2ME_REAL v) {
    return (long) ((float) v * 10000.0f);
}

static inline long c2me_fill_param_distance(long v, long lo, long hi) {
    long above = v - hi;
    long below = lo - v;
    return above > 0L ? above : (below > 0L ? below : 0L);
}

__kernel void c2me_fill_biomes(
        const int members,
        __global const int* params,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global const C2ME_REAL* climCols,
        __global const long* table,
        const int entries,
        __global int* biomes) {
    int gid = get_global_id(0);
    int m = gid / C2ME_FILL_QUARTS;
    if (m >= members) return;
    int q = gid - m * C2ME_FILL_QUARTS;
    int qy = q / 16;
    int qc = q - qy * 16;
    __global const int* p = params + m * 8;
    int x = p[0] + (qc >> 2) * 4;
    int z = p[1] + (qc & 3) * 4;
    int y = C2ME_FILL_MIN_Y + qy * 4;
    C2ME_REAL climate[6];
#if C2ME_FILL_CLIMATE_COLUMN_VALUES > 0
    C2ME_REAL col[C2ME_FILL_CLIMATE_COLUMN_VALUES];
    __global const C2ME_REAL* src = climCols + ((size_t) m * 16 + qc) * C2ME_FILL_CLIMATE_COLUMN_VALUES;
    for (int k = 0; k < C2ME_FILL_CLIMATE_COLUMN_VALUES; k++) col[k] = src[k];
    c2me_fill_climate(x, y, z,
                      noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                      blendDesc, blendPerms, blendMasks, blendDoubles,
                      simplexPerm, col, climate);
#else
    C2ME_REAL unused[1];
    unused[0] = (C2ME_REAL) 0;
    c2me_fill_climate(x, y, z,
                      noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                      blendDesc, blendPerms, blendMasks, blendDoubles,
                      simplexPerm, unused, climate);
#endif
    long target[6];
    for (int i = 0; i < 6; i++) target[i] = c2me_fill_quantize(climate[i]);
    long best = LONG_MAX;
    int bestIndex = 0;
    for (int e = 0; e < entries; e++) {
        __global const long* entry = table + (size_t) e * C2ME_FILL_BIOME_ENTRY;
        long fitness = entry[12] * entry[12];
        for (int i = 0; i < 6; i++) {
            long d = c2me_fill_param_distance(target[i], entry[i * 2], entry[i * 2 + 1]);
            fitness += d * d;
        }
        if (fitness < best) {
            best = fitness;
            bestIndex = e;
        }
    }
    biomes[(size_t) m * C2ME_FILL_QUARTS + q] = bestIndex;
}

#endif /* C2ME_FILL_BIOMES */

/*
 * The interpolated graphs, like the initial density, do most of their work under flat_cache
 * markers -- the offset, factor and jaggedness splines over the continental noises -- which
 * depend on the corner column alone. The host lifts those out into c2me_fill_corner_column,
 * numbered slots read through the interp parameter, and this kernel runs it once per corner
 * column of the chunk; c2me_fill_corners then pays each of the 49 rows only for the 3D part.
 * Same array as input and output, for the same reason as the cell prelude: an inner flat cache
 * takes a lower slot and the outer one reads it.
 */
#if C2ME_FILL_CORNER_COLUMN_VALUES > 0
__kernel void c2me_fill_corner_prelude(
        const int members,
        __global const int* params,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global C2ME_REAL* cornerCols) {
    int gid = get_global_id(0);
    int m = gid / (C2ME_FILL_GRID_SIDE * C2ME_FILL_GRID_SIDE);
    if (m >= members) return;
    int at = gid - m * (C2ME_FILL_GRID_SIDE * C2ME_FILL_GRID_SIDE);
    int zi = at % C2ME_FILL_GRID_SIDE;
    int xi = at / C2ME_FILL_GRID_SIDE;
    __global const int* p = params + m * 8;
    int x = p[0] + xi * C2ME_FILL_CELL_WIDTH;
    int z = p[1] + zi * C2ME_FILL_CELL_WIDTH;
    C2ME_REAL col[C2ME_FILL_CORNER_COLUMN_VALUES];
    for (int k = 0; k < C2ME_FILL_CORNER_COLUMN_VALUES; k++) col[k] = (C2ME_REAL) 0;
    c2me_fill_corner_column(x, 0, z,
                            noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                            blendDesc, blendPerms, blendMasks, blendDoubles,
                            simplexPerm, col, col);
    __global C2ME_REAL* dst = cornerCols + (size_t) gid * C2ME_FILL_CORNER_COLUMN_VALUES;
    for (int k = 0; k < C2ME_FILL_CORNER_COLUMN_VALUES; k++) dst[k] = col[k];
}
#endif

__kernel void c2me_fill_corners(
        const int members,
        __global const int* params,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global C2ME_REAL* grids,
        __global const C2ME_REAL* cornerCols) {
    int gid = get_global_id(0);
    int m = gid / C2ME_FILL_GRID_STRIDE;
    if (m >= members) return;
    int at = gid - m * C2ME_FILL_GRID_STRIDE;

    /* The lattice, in the order c2me_fill_blocks indexes it: x outer, then z, then y. */
    int yi = at % C2ME_FILL_GRID_HEIGHT;
    int t = at / C2ME_FILL_GRID_HEIGHT;
    int zi = t % C2ME_FILL_GRID_SIDE;
    int xi = t / C2ME_FILL_GRID_SIDE;

    __global const int* p = params + m * 8;
    int x = p[0] + xi * C2ME_FILL_CELL_WIDTH;
    int z = p[1] + zi * C2ME_FILL_CELL_WIDTH;
    int y = C2ME_FILL_MIN_Y + yi * C2ME_FILL_CELL_HEIGHT;

    C2ME_REAL out[C2ME_FILL_INTERP];
#if C2ME_FILL_CORNER_COLUMN_VALUES > 0
    /* The column's hoisted flat-cache values, computed by c2me_fill_corner_prelude. */
    C2ME_REAL col[C2ME_FILL_CORNER_COLUMN_VALUES];
    __global const C2ME_REAL* src = cornerCols
            + ((size_t) m * (C2ME_FILL_GRID_SIDE * C2ME_FILL_GRID_SIDE) + t) * C2ME_FILL_CORNER_COLUMN_VALUES;
    for (int k = 0; k < C2ME_FILL_CORNER_COLUMN_VALUES; k++) col[k] = src[k];
    c2me_fill_corner_graphs(x, y, z,
                            noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                            blendDesc, blendPerms, blendMasks, blendDoubles,
                            simplexPerm, col, out);
#else
    /* The interpolated functions are the inside of an interpolator, so none of them reads an
       interpolated value; the parameter is present only because every generated function in
       this translation unit carries it. */
    C2ME_REAL unused[1];
    unused[0] = (C2ME_REAL) 0;
    c2me_fill_corner_graphs(x, y, z,
                            noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                            blendDesc, blendPerms, blendMasks, blendDoubles,
                            simplexPerm, unused, out);
#endif

    __global C2ME_REAL* g = grids + (size_t) m * (C2ME_FILL_INTERP * C2ME_FILL_GRID_STRIDE);
    for (int i = 0; i < C2ME_FILL_INTERP; i++) {
        g[i * C2ME_FILL_GRID_STRIDE + at] = out[i];
    }
}

__kernel void c2me_fill_blocks(
        const int members,
        __global const int* params,
        __global const long* seeds,
        __global const C2ME_REAL* grids,
        __global const int* cells,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global const int* beard,
        __global const float* beardKernel,
        __global uchar* out,
        __global float* debug) {
    int gid = get_global_id(0);
    int m = gid / C2ME_FILL_BLOCKS;
    if (m >= members) return;
    int b = gid - m * C2ME_FILL_BLOCKS;
    int lx = b / (16 * C2ME_FILL_HEIGHT);
    int rem = b - lx * (16 * C2ME_FILL_HEIGHT);
    int lz = rem / C2ME_FILL_HEIGHT;
    int iy = rem - lz * C2ME_FILL_HEIGHT;

    __global const int* p = params + m * 8;
    int x = p[0] + lx;
    int z = p[1] + lz;
    int y = C2ME_FILL_MIN_Y + iy;

    /* Trilinear blend of the corner grids, in vanilla's order: y first, then x, then z. */
    int cx = lx / C2ME_FILL_CELL_WIDTH;
    int cz = lz / C2ME_FILL_CELL_WIDTH;
    int cy = iy / C2ME_FILL_CELL_HEIGHT;
    C2ME_REAL dx = (C2ME_REAL) (lx - cx * C2ME_FILL_CELL_WIDTH) / (C2ME_REAL) C2ME_FILL_CELL_WIDTH;
    C2ME_REAL dz = (C2ME_REAL) (lz - cz * C2ME_FILL_CELL_WIDTH) / (C2ME_REAL) C2ME_FILL_CELL_WIDTH;
    C2ME_REAL dy = (C2ME_REAL) (iy - cy * C2ME_FILL_CELL_HEIGHT) / (C2ME_REAL) C2ME_FILL_CELL_HEIGHT;
    int i000 = (cx * C2ME_FILL_GRID_SIDE + cz) * C2ME_FILL_GRID_HEIGHT + cy;
    int i001 = (cx * C2ME_FILL_GRID_SIDE + cz + 1) * C2ME_FILL_GRID_HEIGHT + cy;
    int i100 = ((cx + 1) * C2ME_FILL_GRID_SIDE + cz) * C2ME_FILL_GRID_HEIGHT + cy;
    int i101 = ((cx + 1) * C2ME_FILL_GRID_SIDE + cz + 1) * C2ME_FILL_GRID_HEIGHT + cy;
    __global const C2ME_REAL* g = grids + (size_t) m * (C2ME_FILL_INTERP * C2ME_FILL_GRID_STRIDE);
    C2ME_REAL interp[C2ME_FILL_INTERP];
    for (int i = 0; i < C2ME_FILL_INTERP; i++) {
        __global const C2ME_REAL* gg = g + i * C2ME_FILL_GRID_STRIDE;
        C2ME_REAL xz00 = c2me_fill_lerp(dy, gg[i000], gg[i000 + 1]);
        C2ME_REAL xz10 = c2me_fill_lerp(dy, gg[i100], gg[i100 + 1]);
        C2ME_REAL xz01 = c2me_fill_lerp(dy, gg[i001], gg[i001 + 1]);
        C2ME_REAL xz11 = c2me_fill_lerp(dy, gg[i101], gg[i101 + 1]);
        C2ME_REAL z0 = c2me_fill_lerp(dx, xz00, xz10);
        C2ME_REAL z1 = c2me_fill_lerp(dx, xz01, xz11);
        interp[i] = c2me_fill_lerp(dz, z0, z1);
    }

    C2ME_REAL results[C2ME_FILL_ROOTS];
    c2me_fill_graphs(x, y, z,
                     noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                     blendDesc, blendPerms, blendMasks, blendDoubles,
                     simplexPerm, interp, results);
    C2ME_REAL density = results[0];
    /* Vanilla's final density for the fill loop is add(finalDensity, beardifier), so the
       structure contribution lands here, before anything reads the sign. */
#if C2ME_FILL_DEBUG
    double dbg_beard = 0.0;
#endif
    if ((p[5] | p[6]) != 0) {
        double beardValue = c2me_fill_beardify(beard + (size_t) m * C2ME_FILL_BEARD_STRIDE,
                p[5], p[6], beardKernel, x, y, z);
#if C2ME_FILL_DEBUG
        dbg_beard = beardValue;
#endif
        density += (C2ME_REAL) beardValue;
    }
#define C2ME_FILL_CALL(fn, dst) fn(x, y, z, \
        noiseDesc, noisePerms, noiseMasks, noiseDoubles, \
        blendDesc, blendPerms, blendMasks, blendDoubles, \
        simplexPerm, interp, dst)

    int state = C2ME_FILL_DEFAULT;
    int update = 0;
#if C2ME_FILL_DEBUG
    float dbg_r1 = -1.0f, dbg_r2 = -1.0f, dbg_r3 = -1.0f;
    C2ME_REAL dbg_richness = (C2ME_REAL) -1;
#endif

    state = c2me_fill_aquifer_state(x, y, z, density, interp,
            cells + (size_t) m * (4 * C2ME_FILL_CELLS), p,
            noiseDesc, noisePerms, noiseMasks, noiseDoubles,
            blendDesc, blendPerms, blendMasks, blendDoubles,
            simplexPerm, &update);

#if C2ME_FILL_VEINS
    if (state == C2ME_FILL_DEFAULT) {
        C2ME_REAL toggle = results[1];
        int copper = toggle > (C2ME_REAL) 0;
        int veinMinY = copper ? 0 : -60;
        int veinMaxY = copper ? 50 : -8;
        C2ME_REAL strength = fabs(toggle);
        int above = veinMaxY - y;
        int below = y - veinMinY;
        if (above >= 0 && below >= 0) {
            int edge = min(above, below);
            C2ME_REAL roundoff = c2me_fill_clamped_map((C2ME_REAL) edge, (C2ME_REAL) 0.0,
                    (C2ME_REAL) 20.0, (C2ME_REAL) -0.2, (C2ME_REAL) 0.0);
            if (!(strength + roundoff < (C2ME_REAL) 0.4f)) {
                ulong lo = (ulong) seeds[0] ^ (ulong) c2me_fill_getseed(x, y, z);
                ulong hi = (ulong) seeds[1];
                if ((lo | hi) == 0UL) {
                    lo = 0x9E3779B97F4A7C15UL;
                    hi = 0x6A09E667F3BCC909UL;
                }
                float r1 = c2me_fill_xoro_float(&lo, &hi);
#if C2ME_FILL_DEBUG
                dbg_r1 = r1;
#endif
                if (!(r1 > 0.7f)) {
                    C2ME_REAL ridged[1];
                    C2ME_FILL_CALL(c2me_fill_ridged, ridged);
                    if (!(ridged[0] >= (C2ME_REAL) 0)) {
                        C2ME_REAL richness = c2me_fill_clamped_map(strength, (C2ME_REAL) 0.4f,
                                (C2ME_REAL) 0.6f, (C2ME_REAL) 0.1f, (C2ME_REAL) 0.3f);
                        float r2 = c2me_fill_xoro_float(&lo, &hi);
#if C2ME_FILL_DEBUG
                        dbg_r2 = r2;
                        dbg_richness = richness;
#endif
                        C2ME_REAL gap[1];
                        gap[0] = (C2ME_REAL) 0;
                        if ((C2ME_REAL) r2 < richness) {
                            C2ME_FILL_CALL(c2me_fill_gap, gap);
                        }
                        if ((C2ME_REAL) r2 < richness && gap[0] > (C2ME_REAL) -0.3f) {
                            float r3 = c2me_fill_xoro_float(&lo, &hi);
#if C2ME_FILL_DEBUG
                            dbg_r3 = r3;
#endif
                            state = r3 < 0.02f ? (copper ? 5 : 8) : (copper ? 4 : 7);
                        } else {
                            state = copper ? 6 : 9;
                        }
                    }
                }
            }
        }
    }
#endif

    out[(size_t) m * C2ME_FILL_BLOCKS + b] = (uchar) (state | (update << 4));
#if C2ME_FILL_DEBUG
    __global float* d = debug + ((size_t) m * C2ME_FILL_BLOCKS + b) * 8;
    d[0] = (float) density;
    d[1] = (float) results[(C2ME_FILL_ROOTS > 1) ? 1 : 0];
    d[2] = (float) dbg_beard;
    d[3] = (float) (p[5] + p[6] * 1000);
    d[4] = dbg_r1;
    d[5] = dbg_r2;
    d[6] = dbg_r3;
    d[7] = (float) dbg_richness;
#endif
}
