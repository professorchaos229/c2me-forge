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

package com.ishland.c2me.opts.worldgen.vanilla.common;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.BitSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ore blobs stamped from precomputed shapes instead of built per placement.
 *
 * <p>Vanilla's ore feature spends its time on shape rather than on blocks: it draws an angle,
 * lays {@code size} spheres along a line, prunes the ones another sphere swallows, and then
 * walks a bounding box testing every position against three squared radii, asking the level
 * whether each is outside the build height. In this pack's profile that arithmetic and those
 * range checks are two thirds of the feature, ahead of reading and writing the blocks.
 *
 * <p>The shape is a function of the random draws alone -- nothing in it depends on where the
 * blob is -- so it can be built once and moved. This holds a set of variants per blob size,
 * each produced by running vanilla's own geometry at the origin and recording the offsets it
 * would have visited, in the order it visits them. A placement then draws one number to choose
 * a variant and walks the recorded offsets.
 *
 * <p>What that gives up, and what it keeps. Kept: the block a blob is anchored at, the number
 * of blocks it covers, the shapes themselves and their distribution, the target rules that
 * decide stone against deepslate, the air-exposure discard, and vanilla's own write path
 * (straight into the section, no heightmap update, as the ore feature does). Given up: which
 * of the possible shapes a particular blob gets, since a placement picks from a fixed set of
 * {@value #VARIANTS} per size rather than drawing a fresh one; and the surface test that skips
 * a blob entirely, which vanilla runs over the whole footprint and this runs at the blob's
 * centre. Two blobs of the same size in the same world may therefore be the same shape, and a
 * blob straddling the edge of a hill may be placed where vanilla would skip it, or the other
 * way round.
 *
 * <p>Deterministic: the variants are built from fixed seeds, and the draw that picks one comes
 * from the feature's own random, which vanilla seeds per feature and position. The same seed
 * gives the same world, and no other feature's random sequence changes, since vanilla reseeds
 * for each placed feature.
 */
public final class ApproximateOres {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME");

    /** Shapes kept per blob size. */
    private static final int VARIANTS = Math.max(1, Integer.getInteger("c2me.approximateOreVariants", 32));

    /** Vanilla's codec caps the size at 64; mods that raise it fall back to vanilla. */
    private static final int MAX_SIZE = 64;

    /** Offsets packed as (dx + 32) << 12 | (dy + 32) << 6 | (dz + 32). */
    private static final int OFFSET_BIAS = 32;

    private static final int[][][] STAMPS = new int[MAX_SIZE + 1][][];

    private static final AtomicLong blobs = new AtomicLong();
    private static final AtomicLong stamped = new AtomicLong();
    private static final AtomicLong declined = new AtomicLong();
    private static final AtomicLong placedBlocks = new AtomicLong();

    private ApproximateOres() {
    }

    public static String describe() {
        long n = blobs.get();
        if (n == 0) return "";
        return String.format("; approximate ores: %d blobs stamped, %d declined, %d blocks placed",
                stamped.get(), declined.get(), placedBlocks.get());
    }

    /**
     * Places one blob from a stamp.
     *
     * @return true when the blob placed a block, as the feature's contract requires; or null
     *         when this placement is not one the stamps cover and vanilla should run
     */
    public static Boolean place(FeaturePlaceContext<OreConfiguration> context) {
        OreConfiguration config = context.config();
        int size = config.size;
        if (size <= 0 || size > MAX_SIZE) return null;
        WorldGenLevel level = context.level();
        if (!(level instanceof WorldGenRegion region)) return null;
        blobs.incrementAndGet();
        RandomSource random = context.random();
        BlockPos origin = context.origin();

        // Vanilla runs this test over the whole footprint and gives up on the blob if every
        // column of it is above the terrain; the centre answers it for the price of one lookup.
        int floor = level.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, origin.getX(), origin.getZ());
        int lowest = origin.getY() - 2 - Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
        if (lowest > floor) {
            declined.incrementAndGet();
            return Boolean.FALSE;
        }

        int[] stamp = stampFor(size, random.nextInt(VARIANTS));
        List<OreConfiguration.TargetBlockState> targets = config.targetStates;
        int targetCount = targets.size();
        float discard = config.discardChanceOnAirExposure;

        ChunkPos centre = region.getCenter();
        int minChunkX = centre.x - 1;
        int maxChunkX = centre.x + 1;
        int minChunkZ = centre.z - 1;
        int maxChunkZ = centre.z + 1;
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();

        ChunkAccess chunk = null;
        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        LevelChunkSection section = null;
        int sectionY = Integer.MIN_VALUE;

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int placed = 0;
        for (int packed : stamp) {
            int x = origin.getX() + ((packed >>> 12) & 63) - OFFSET_BIAS;
            int y = origin.getY() + ((packed >>> 6) & 63) - OFFSET_BIAS;
            int z = origin.getZ() + (packed & 63) - OFFSET_BIAS;
            if (y < minY || y >= maxY) continue;
            int cx = x >> 4;
            int cz = z >> 4;
            // What WorldGenRegion.ensureCanWrite tests, without building a position for it.
            if (cx < minChunkX || cx > maxChunkX || cz < minChunkZ || cz > maxChunkZ) continue;
            if (cx != chunkX || cz != chunkZ) {
                chunk = region.getChunk(cx, cz);
                chunkX = cx;
                chunkZ = cz;
                section = null;
                sectionY = Integer.MIN_VALUE;
            }
            int sy = y >> 4;
            if (sy != sectionY || section == null) {
                int index = chunk.getSectionIndex(y);
                if (index < 0 || index >= chunk.getSections().length) continue;
                section = chunk.getSection(index);
                sectionY = sy;
            }
            int lx = x & 15;
            int ly = y & 15;
            int lz = z & 15;
            BlockState state = section.getBlockState(lx, ly, lz);
            for (int t = 0; t < targetCount; t++) {
                OreConfiguration.TargetBlockState target = targets.get(t);
                if (!target.target.test(state, random)) continue;
                if (discard > 0.0F && !(random.nextFloat() >= discard)) {
                    pos.set(x, y, z);
                    if (adjacentToAir(region, pos)) break;
                }
                section.setBlockState(lx, ly, lz, target.state, false);
                placed++;
                break;
            }
        }
        long done = stamped.incrementAndGet();
        if (done % 50_000 == 0) LOGGER.info("{}", describe().substring(2));
        placedBlocks.addAndGet(placed);
        return placed > 0;
    }

    /** Vanilla's air-exposure test, through the region's own block access. */
    private static boolean adjacentToAir(WorldGenRegion region, BlockPos.MutableBlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.values()) {
            pos.set(x + direction.getStepX(), y + direction.getStepY(), z + direction.getStepZ());
            if (region.getBlockState(pos).isAir()) {
                pos.set(x, y, z);
                return true;
            }
        }
        pos.set(x, y, z);
        return false;
    }

    private static int[] stampFor(int size, int variant) {
        int[][] bySize = STAMPS[size];
        if (bySize == null) {
            synchronized (STAMPS) {
                bySize = STAMPS[size];
                if (bySize == null) {
                    bySize = new int[VARIANTS][];
                    for (int v = 0; v < VARIANTS; v++) {
                        bySize[v] = build(size, v);
                    }
                    STAMPS[size] = bySize;
                    LOGGER.debug("Built {} ore stamps for size {}", VARIANTS, size);
                }
            }
        }
        return bySize[variant];
    }

    /**
     * Vanilla's blob geometry at the origin, recording the positions it would write to.
     *
     * <p>The body below is {@code OreFeature.place} and {@code doPlace} with the block work
     * replaced by an offset being recorded; every number that shapes the blob is drawn in
     * vanilla's order from a source seeded by the size and the variant.
     */
    private static int[] build(int size, int variant) {
        RandomSource random = new XoroshiroRandomSource(0x9E3779B97F4A7C15L * (size + 1L),
                0xC2B2AE3D27D4EB4FL * (variant + 1L));
        float f = random.nextFloat() * (float) Math.PI;
        float f1 = (float) size / 8.0F;
        int i = Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double d0 = Math.sin(f) * (double) f1;
        double d1 = -Math.sin(f) * (double) f1;
        double d2 = Math.cos(f) * (double) f1;
        double d3 = -Math.cos(f) * (double) f1;
        double d4 = random.nextInt(3) - 2;
        double d5 = random.nextInt(3) - 2;
        int k = -Mth.ceil(f1) - i;
        int l = -2 - i;
        int i1 = -Mth.ceil(f1) - i;
        int j1 = 2 * (Mth.ceil(f1) + i);
        int k1 = 2 * (2 + i);

        BitSet bitset = new BitSet(j1 * k1 * j1);
        int j = size;
        double[] adouble = new double[j * 4];
        for (int m = 0; m < j; ++m) {
            float f2 = (float) m / (float) j;
            double d6 = Mth.lerp(f2, d0, d1);
            double d7 = Mth.lerp(f2, d4, d5);
            double d8 = Mth.lerp(f2, d2, d3);
            double d9 = random.nextDouble() * (double) j / 16.0D;
            double d10 = ((double) (Mth.sin((float) Math.PI * f2) + 1.0F) * d9 + 1.0D) / 2.0D;
            adouble[m * 4] = d6;
            adouble[m * 4 + 1] = d7;
            adouble[m * 4 + 2] = d8;
            adouble[m * 4 + 3] = d10;
        }
        for (int l3 = 0; l3 < j - 1; ++l3) {
            if (!(adouble[l3 * 4 + 3] <= 0.0D)) {
                for (int i4 = l3 + 1; i4 < j; ++i4) {
                    if (!(adouble[i4 * 4 + 3] <= 0.0D)) {
                        double d8 = adouble[l3 * 4] - adouble[i4 * 4];
                        double d10 = adouble[l3 * 4 + 1] - adouble[i4 * 4 + 1];
                        double d12 = adouble[l3 * 4 + 2] - adouble[i4 * 4 + 2];
                        double d14 = adouble[l3 * 4 + 3] - adouble[i4 * 4 + 3];
                        if (d14 * d14 > d8 * d8 + d10 * d10 + d12 * d12) {
                            if (d14 > 0.0D) {
                                adouble[i4 * 4 + 3] = -1.0D;
                            } else {
                                adouble[l3 * 4 + 3] = -1.0D;
                            }
                        }
                    }
                }
            }
        }

        int[] out = new int[64];
        int count = 0;
        for (int j4 = 0; j4 < j; ++j4) {
            double d9 = adouble[j4 * 4 + 3];
            if (d9 < 0.0D) continue;
            double d11 = adouble[j4 * 4];
            double d13 = adouble[j4 * 4 + 1];
            double d15 = adouble[j4 * 4 + 2];
            int k4 = Math.max(Mth.floor(d11 - d9), k);
            int l2 = Math.max(Mth.floor(d13 - d9), l);
            int i2 = Math.max(Mth.floor(d15 - d9), i1);
            int j2 = Math.max(Mth.floor(d11 + d9), k4);
            int k2 = Math.max(Mth.floor(d13 + d9), l2);
            int l1 = Math.max(Mth.floor(d15 + d9), i2);
            for (int x = k4; x <= j2; ++x) {
                double dx = ((double) x + 0.5D - d11) / d9;
                if (!(dx * dx < 1.0D)) continue;
                for (int y = l2; y <= k2; ++y) {
                    double dy = ((double) y + 0.5D - d13) / d9;
                    if (!(dx * dx + dy * dy < 1.0D)) continue;
                    for (int z = i2; z <= l1; ++z) {
                        double dz = ((double) z + 0.5D - d15) / d9;
                        if (!(dx * dx + dy * dy + dz * dz < 1.0D)) continue;
                        int index = x - k + (y - l) * j1 + (z - i1) * j1 * k1;
                        if (index < 0 || index >= bitset.size() || bitset.get(index)) continue;
                        bitset.set(index);
                        if (x < -OFFSET_BIAS || x >= OFFSET_BIAS
                                || y < -OFFSET_BIAS || y >= OFFSET_BIAS
                                || z < -OFFSET_BIAS || z >= OFFSET_BIAS) {
                            continue;
                        }
                        if (count == out.length) {
                            int[] bigger = new int[out.length * 2];
                            System.arraycopy(out, 0, bigger, 0, out.length);
                            out = bigger;
                        }
                        out[count++] = ((x + OFFSET_BIAS) << 12) | ((y + OFFSET_BIAS) << 6) | (z + OFFSET_BIAS);
                    }
                }
            }
        }
        int[] trimmed = new int[count];
        System.arraycopy(out, 0, trimmed, 0, count);
        return trimmed;
    }

    /** For the harness: the number of blocks a size's variants cover, to compare against vanilla. */
    public static int[] variantSizes(int size) {
        int[] sizes = new int[VARIANTS];
        for (int v = 0; v < VARIANTS; v++) sizes[v] = stampFor(size, v).length;
        return sizes;
    }

    /** Unused, kept so a section index computed here is read the same way as vanilla's. */
    static int sectionIndexOf(BlockPos pos) {
        return SectionPos.blockToSectionCoord(pos.getY());
    }
}
