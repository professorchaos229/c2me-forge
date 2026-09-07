/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.aquifer;

import com.ishland.c2me.opts.worldgen.general.common.random_instances.RandomUtils;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.biome.OverworldBiomeBuilder;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.apache.commons.lang3.mutable.MutableDouble;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Aquifer.NoiseBasedAquifer.class)
public abstract class MixinAquiferSamplerImpl implements com.ishland.c2me.base.common.theinterface.IAquiferCellTable {

    @Shadow
    @Final
    private int minGridX;

    @Shadow
    @Final
    private int minGridY;

    @Shadow
    @Final
    private int minGridZ;

    @Shadow
    @Final
    private int gridSizeZ;

    @Shadow @Final private int gridSizeX;

    @Shadow @Final private long[] aquiferLocationCache;

    @Shadow @Final private PositionalRandomFactory positionalRandomFactory;

    @Shadow
    @Final
    private Aquifer.FluidStatus[] aquiferCache;

    @Shadow
    @Final
    private static int[][] SURFACE_SAMPLING_OFFSETS_IN_CHUNKS;

    @Shadow
    @Final
    private NoiseChunk noiseChunk;

    @Shadow
    @Final
    private DensityFunction barrierNoise;

    @Shadow
    @Final
    private DensityFunction fluidLevelFloodednessNoise;

    @Shadow
    @Final
    private DensityFunction fluidLevelSpreadNoise;

    @Shadow
    @Final
    private DensityFunction lavaNoise;

    @Shadow
    @Final
    private static double FLOWING_UPDATE_SIMULARITY;

    @Shadow
    private boolean shouldScheduleFluidUpdate;

    @Shadow
    @Final
    private Aquifer.FluidPicker globalFluidPicker;

    @Shadow protected abstract int getIndex(int x, int y, int z);

    @Shadow
    protected static double similarity(int i, int a) {
        throw new AbstractMethodError();
    }

    @Shadow protected abstract int computeRandomizedFluidSurfaceLevel(int blockX, int blockY, int blockZ, int surfaceHeightEstimate);

    @Shadow protected abstract Aquifer.FluidStatus computeFluid(int blockX, int blockY, int blockZ);

    @Shadow @Final private DensityFunction erosion;

    @Shadow @Final private DensityFunction depth;

    @Unique
    private int c2me$packed1;
    @Unique
    private int c2me$packed2;
    @Unique
    private int c2me$packed3;
    @Unique
    private int c2me$packed4;

    @Unique
    private double c2me$mutableDoubleThingy;

    @Unique
    private short[] c2me$packedBlockPositions;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void onInit(CallbackInfo info) {
        // preload position cache
        if (this.aquiferLocationCache.length % (this.gridSizeX * this.gridSizeZ) != 0) {
            throw new AssertionError("Array length");
        }

        int sizeY = this.aquiferLocationCache.length / (this.gridSizeX * this.gridSizeZ);

        this.c2me$packedBlockPositions = new short[this.aquiferLocationCache.length];

        final RandomSource random = RandomUtils.getRandom(this.positionalRandomFactory);
        // index: y, z, x
        for (int y = 0; y < sizeY; y++) {
            for (int z = 0; z < this.gridSizeZ; z++) {
                for (int x = 0; x < this.gridSizeX; x++) {
                    final int x1 = x + this.minGridX;
                    final int y1 = y + this.minGridY;
                    final int z1 = z + this.minGridZ;
                    RandomUtils.derive(this.positionalRandomFactory, random, x1, y1, z1);
                    int r0 = random.nextInt(10);
                    int r1 = random.nextInt(9);
                    int r2 = random.nextInt(10);
                    int x2 = x1 * 16 + r0;
                    int y2 = y1 * 12 + r1;
                    int z2 = z1 * 16 + r2;
                    int index = this.getIndex(x1, y1, z1);
                    this.aquiferLocationCache[index] = BlockPos.asLong(x2, y2, z2);
                    this.c2me$packedBlockPositions[index] = (short) ((r0 << 8) | (r1 << 4) | r2);
                }
            }
        }
        for (long blockPosition : this.aquiferLocationCache) {
            if (blockPosition == Long.MAX_VALUE) {
                throw new AssertionError("Array initialization");
            }
        }
    }

    @Unique
    private static int c2me$unpackPackedX(int packed) {
        return packed >> 8;
    }

    @Unique
    private static int c2me$unpackPackedY(int packed) {
        return (packed >> 4) & 0b1111;
    }

    @Unique
    private static int c2me$unpackPackedZ(int packed) {
        return packed & 0b1111;
    }

    @Unique
    private static int c2me$unpackPackedDist(int packed) {
        return packed >> 20;
    }

    private static int c2me$unpackPackedPosIdx(int packed) {
        return packed & 0xffff;
    }

    /**
     * @author ishland
     * @reason make C2 happier by splitting method into many
     */
    @Overwrite
    public BlockState computeSubstance(DensityFunction.FunctionContext pos, double density) {
        int i = pos.blockX();
        int j = pos.blockY();
        int k = pos.blockZ();
        if (density > 0.0) {
            this.shouldScheduleFluidUpdate = false;
            return null;
        } else {
            Aquifer.FluidStatus fluidLevel = this.globalFluidPicker.computeFluid(i, j, k);
            // removed lowpass
            if (fluidLevel.at(j).is(Blocks.LAVA)) {
                this.shouldScheduleFluidUpdate = false;
                return Blocks.LAVA.defaultBlockState();
            } else {
                aquiferExtracted$refreshDistPosIdx(i, j, k);
                return aquiferExtracted$applyPost(pos, density, j, i, k);
            }
        }
    }

    @Unique
    private @Nullable BlockState aquiferExtracted$applyPost(DensityFunction.FunctionContext pos, double density, int j, int i, int k) {
        Aquifer.FluidStatus fluidLevel2 = this.c2me$getWaterLevelIndexed(c2me$unpackPackedPosIdx(this.c2me$packed1));
        double d = similarity(c2me$unpackPackedDist(this.c2me$packed1), c2me$unpackPackedDist(this.c2me$packed2));
        BlockState blockState = fluidLevel2.at(j);
        if (d <= 0.0) {
            if (d >= FLOWING_UPDATE_SIMULARITY) {
                Aquifer.FluidStatus fluidLevel3 = this.c2me$getWaterLevelIndexed(c2me$unpackPackedPosIdx(this.c2me$packed2));
                this.shouldScheduleFluidUpdate = !fluidLevel2.equals(fluidLevel3);
            } else {
                this.shouldScheduleFluidUpdate = false;
            }
            return blockState;
        } else if (blockState.is(Blocks.WATER) && this.globalFluidPicker.computeFluid(i, j - 1, k).at(j - 1).is(Blocks.LAVA)) {
            this.shouldScheduleFluidUpdate = true;
            return blockState;
        } else {
//            MutableDouble mutableDouble = new MutableDouble(Double.NaN); // 234MB/s alloc rate at 480 cps
            this.c2me$mutableDoubleThingy = Double.NaN;
            Aquifer.FluidStatus fluidLevel3 = this.c2me$getWaterLevelIndexed(c2me$unpackPackedPosIdx(this.c2me$packed2));
            double e = d * this.c2me$calculateDensityModified(pos, fluidLevel2, fluidLevel3);
            if (density + e > 0.0) {
                this.shouldScheduleFluidUpdate = false;
                return null;
            } else {
                return aquiferExtracted$getFinalBlockState(pos, density, d, fluidLevel2, fluidLevel3, blockState);
            }
        }
    }

    @Unique
    private BlockState aquiferExtracted$getFinalBlockState(DensityFunction.FunctionContext pos, double density, double d, Aquifer.FluidStatus fluidLevel2, Aquifer.FluidStatus fluidLevel3, BlockState blockState) {
        Aquifer.FluidStatus fluidLevel4 = this.c2me$getWaterLevelIndexed(c2me$unpackPackedPosIdx(this.c2me$packed3));
        int dist1 = c2me$unpackPackedDist(this.c2me$packed1);
        int dist2 = c2me$unpackPackedDist(this.c2me$packed2);
        int dist3 = c2me$unpackPackedDist(this.c2me$packed3);
        int dist4 = c2me$unpackPackedDist(this.c2me$packed4);
        double f = similarity(dist1, dist3);
        if (aquiferExtracted$extractedCheckFG(pos, density, d, fluidLevel2, f, fluidLevel4)) return null;

        double h = similarity(dist2, dist3);
        if (aquiferExtracted$extractedCheckFG(pos, density, d, fluidLevel3, h, fluidLevel4)) return null;

//        this.shouldScheduleFluidUpdate = true;
        boolean bl = !fluidLevel2.equals(fluidLevel3);
        boolean bl2 = h >= FLOWING_UPDATE_SIMULARITY && !fluidLevel3.equals(fluidLevel4);
        boolean bl3 = f >= FLOWING_UPDATE_SIMULARITY && !fluidLevel2.equals(fluidLevel4);
        if (!bl && !bl2 && !bl3) {
            this.shouldScheduleFluidUpdate = f >= FLOWING_UPDATE_SIMULARITY
                    && similarity(dist1, dist4) >= FLOWING_UPDATE_SIMULARITY
                    && !fluidLevel2.equals(this.c2me$getWaterLevelIndexed(c2me$unpackPackedPosIdx(this.c2me$packed4)));
        } else {
            this.shouldScheduleFluidUpdate = true;
        }
        return blockState;
    }

    @Unique
    private boolean aquiferExtracted$extractedCheckFG(DensityFunction.FunctionContext pos, double density, double d, Aquifer.FluidStatus fluidLevel2, double f, Aquifer.FluidStatus fluidLevel4) {
        if (f > 0.0) {
            double g = d * f * this.c2me$calculateDensityModified(pos, fluidLevel2, fluidLevel4);
            if (density + g > 0.0) {
                this.shouldScheduleFluidUpdate = false;
                return true;
            }
        }
        return false;
    }

    @Unique
    private void aquiferExtracted$refreshDistPosIdx(int x, int y, int z) {
        int gx = (x - 5) >> 4;
        int gy = Math.floorDiv(y + 1, 12);
        int gz = (z - 5) >> 4;
        int A = Integer.MAX_VALUE;
        int B = Integer.MAX_VALUE;
        int C = Integer.MAX_VALUE;
        int D = Integer.MAX_VALUE;

        int index = 12; // 12 max
        for (int offY = -1; offY <= 1; ++offY) {
            int gymul = (gy + offY) * 12;
            for (int offZ = 0; offZ <= 1; ++offZ) {
                int gzmul = (gz + offZ) << 4;

                int index0 = index - 1;
                int posIdx0 = this.getIndex(gx, gy + offY, gz + offZ);
                int position0 = this.c2me$packedBlockPositions[posIdx0];
                int dx0 = (gx << 4) + c2me$unpackPackedX(position0) - x;
                int dy0 = gymul + c2me$unpackPackedY(position0) - y;
                int dz0 = gzmul + c2me$unpackPackedZ(position0) - z;
                int dist_0 = dx0 * dx0 + dy0 * dy0 + dz0 * dz0;

                int index1 = index - 2;
                int posIdx1 = posIdx0 + 1;
                int position1 = this.c2me$packedBlockPositions[posIdx1];
                int dx1 = ((gx + 1) << 4) + c2me$unpackPackedX(position1) - x;
                int dy1 = gymul + c2me$unpackPackedY(position1) - y;
                int dz1 = gzmul + c2me$unpackPackedZ(position1) - z;
                int dist_1 = dx1 * dx1 + dy1 * dy1 + dz1 * dz1;

                int p0 = (dist_0 << 20) | (index0 << 16) | posIdx0;
                if (p0 <= C) {
                    int n01 = Math.max(A, p0);
                    A = Math.min(A, p0);

                    int n02 = Math.max(B, n01);
                    B = Math.min(B, n01);

                    int n03 = Math.max(C, n02);
                    C = Math.min(C, n02);

                    D = Math.min(D, n03);
                }

                int p1 = (dist_1 << 20) | (index1 << 16) | posIdx1;
                if (p1 <= C) {
                    int n11 = Math.max(A, p1);
                    A = Math.min(A, p1);

                    int n12 = Math.max(B, n11);
                    B = Math.min(B, n11);

                    int n13 = Math.max(C, n12);
                    C = Math.min(C, n12);

                    D = Math.min(D, n13);
                }

                index -= 2;
            }
        }

        this.c2me$packed1 = A;
        this.c2me$packed2 = B;
        this.c2me$packed3 = C;
        this.c2me$packed4 = D;
    }

    @Unique
    private Aquifer.FluidStatus c2me$getWaterLevelIndexed(int index) {
        return this.c2me$getWaterLevel1_21_9(index);
    }

    @Override
    public int c2me$cellCount() {
        return this.aquiferLocationCache.length;
    }

    /**
     * Every cell's status at once, for the GPU block fill. Goes through the same per-index
     * path the block loop uses, so the cross-chunk cache serves it and the identities of the
     * shared picker statuses survive.
     */
    @Override
    public boolean c2me$fillCellTable(int[] out, BlockState defaultFluid,
                                      Aquifer.FluidStatus sharedWater, Aquifer.FluidStatus sharedLava) {
        final long[] positions = this.aquiferLocationCache;
        final BlockState lava = Blocks.LAVA.defaultBlockState();
        for (int i = 0; i < positions.length; i++) {
            final Aquifer.FluidStatus status = this.c2me$getWaterLevelIndexed(i);
            final int type;
            if (status.fluidType == lava) type = 1;
            else if (status.fluidType == defaultFluid) type = 0;
            else return false;
            final int identity = status == sharedWater ? 1 : status == sharedLava ? 2 : 0;
            final long position = positions[i];
            out[i * 4] = BlockPos.getX(position);
            out[i * 4 + 1] = BlockPos.getY(position);
            out[i * 4 + 2] = BlockPos.getZ(position);
            out[i * 4 + 3] = (status.fluidLevel << 3) | (identity << 1) | type;
        }
        return true;
    }

    @Override
    public void c2me$seedCellTable(int[] cells, BlockState defaultFluid,
                                   Aquifer.FluidStatus sharedWater, Aquifer.FluidStatus sharedLava) {
        if (cells.length != this.aquiferLocationCache.length * 4) return;
        Aquifer.FluidStatus[] statuses = com.ishland.c2me.base.common.AquiferCellCache.seed(
                this.positionalRandomFactory, cells, defaultFluid, sharedWater, sharedLava);
        for (int i = 0; i < statuses.length; i++) {
            if (this.aquiferCache[i] == null) this.aquiferCache[i] = statuses[i];
        }
    }

    /**
     * Fluid statuses shared across chunks and across worker threads, per dimension.
     *
     * <p>The per-chunk {@code aquiferCache} above deduplicates queries within one chunk, but the
     * cells live on a seed-jittered grid that neighbouring chunks share: every chunk whose
     * aquifer probes reach a cell recomputes that cell's status from scratch. Computing one is
     * far from free -- it evaluates erosion and depth at the cell for the deep-dark check plus
     * the floodedness/spread/lava noises, and on a pack with deep continental noise stacks that
     * was measured (JFR, GPU-assisted run) at roughly a third of all worldgen CPU, concentrated
     * in two shifted-noise stacks.
     *
     * <p>Shared across threads, and that is not a nicety: the redundancy is between
     * *neighbouring chunks*, which land on different workers, so a per-thread cache was measured
     * to recover only a fifth of the waste -- a cell's reuse window almost never stays on one
     * thread. Sharing needs no locks: the table is a fixed-size array of immutable (key, status)
     * pairs behind volatile reads, so a race costs at worst a recomputation of a value that is a
     * pure function of its key, never a wrong answer. Collisions simply overwrite -- eviction by
     * hash, which suits a generation front that moves through space and does not revisit.
     *
     * <p>Correctness rests on the same argument as the structure height cache: the status is a
     * pure function of the jittered cell position and the world's random state. The key is the
     * packed jittered position -- deterministic per seed -- and tables are chosen per
     * {@link PositionalRandomFactory} identity so two dimensions can never share an entry.
     * {@link Aquifer.FluidStatus} is immutable, so sharing instances is safe.
     */

    /**
     * Hit-rate accounting, off unless asked for.
     *
     * <p>The counters are on the hot path across every worker, so they are behind a static final
     * flag the JIT folds away when unset -- and they exist at all because the first version of
     * this cache looked like it was working while leaving two thirds of the win on the table.
     * A hit rate is the difference between knowing that and inferring it.
     */
    @Unique
    private static final boolean C2ME$FLUID_CACHE_STATS = Boolean.getBoolean("c2me.aquiferCacheStats");

    @Unique
    private static final java.util.concurrent.atomic.AtomicLong c2me$fluidCacheHits =
            new java.util.concurrent.atomic.AtomicLong();

    @Unique
    private static final java.util.concurrent.atomic.AtomicLong c2me$fluidCacheMisses =
            new java.util.concurrent.atomic.AtomicLong();

    @Unique
    private static void c2me$recordFluidCache(boolean hit) {
        long misses;
        if (hit) {
            c2me$fluidCacheHits.incrementAndGet();
            return;
        }
        misses = c2me$fluidCacheMisses.incrementAndGet();
        if (misses % 250_000 == 0) {
            long hits = c2me$fluidCacheHits.get();
            org.slf4j.LoggerFactory.getLogger("C2ME").info(
                    "aquifer fluid cache: {} hits, {} misses ({}% hit rate), {} slots",
                    hits, misses, Math.round(100.0 * hits / (hits + misses)),
                    com.ishland.c2me.base.common.AquiferCellCache.SIZE);
        }
    }

    @Unique
    private Aquifer.FluidStatus c2me$getWaterLevel1_21_9(final int index) {
        Aquifer.FluidStatus oldStatus = this.aquiferCache[index];
        if (oldStatus != null) {
            return oldStatus;
        }
        long location = this.aquiferLocationCache[index];
        if (!com.ishland.c2me.opts.worldgen.vanilla.common.Config.cacheAquiferFluidStatus) {
            Aquifer.FluidStatus status = this.computeFluid(BlockPos.getX(location), BlockPos.getY(location), BlockPos.getZ(location));
            this.aquiferCache[index] = status;
            return status;
        }

        java.util.concurrent.atomic.AtomicReferenceArray<com.ishland.c2me.base.common.AquiferCellCache.Entry> shared =
                com.ishland.c2me.base.common.AquiferCellCache.table(this.positionalRandomFactory);
        Aquifer.FluidStatus cached = com.ishland.c2me.base.common.AquiferCellCache.get(shared, location);
        if (cached != null) {
            if (C2ME$FLUID_CACHE_STATS) c2me$recordFluidCache(true);
            this.aquiferCache[index] = cached;
            return cached;
        }
        if (C2ME$FLUID_CACHE_STATS) c2me$recordFluidCache(false);
        Aquifer.FluidStatus status = this.computeFluid(BlockPos.getX(location), BlockPos.getY(location), BlockPos.getZ(location));
        com.ishland.c2me.base.common.AquiferCellCache.put(shared, location, status);
        this.aquiferCache[index] = status;
        return status;
    }

    /**
     * @author ishland
     * @reason optimize
     */
    @Overwrite
    private int computeSurfaceLevel(int blockX, int blockY, int blockZ, Aquifer.FluidStatus defaultFluidLevel, int surfaceHeightEstimate, boolean bl) {
        DensityFunction.SinglePointContext unblendedNoisePos = new DensityFunction.SinglePointContext(blockX, blockY, blockZ);
        double d;
        double e;
        if (OverworldBiomeBuilder.isDeepDarkRegion(this.erosion, this.depth, unblendedNoisePos)) {
            d = -1.0;
            e = -1.0;
        } else {
            int i = surfaceHeightEstimate + 8 - blockY;
            double f = bl ? Mth.clampedLerp(1.0, 0.0, (double) i / 64.0) : 0.0; // inline
            double g = Mth.clamp(this.fluidLevelFloodednessNoise.compute(unblendedNoisePos), -1.0, 1.0);
            d = g + 0.8 + (f - 1.0) * 1.2; // inline
            e = g + 0.3 + (f - 1.0) * 1.1; // inline
        }

        int i;
        if (e > 0.0) {
            i = defaultFluidLevel.fluidLevel;
        } else if (d > 0.0) {
            i = this.computeRandomizedFluidSurfaceLevel(blockX, blockY, blockZ, surfaceHeightEstimate);
        } else {
            i = DimensionType.WAY_BELOW_MIN_Y;
        }

        return i;
    }

    /**
     * @author ishland
     * @reason optimize, split method into many
     */
    @Overwrite
    private double calculatePressure(
            DensityFunction.FunctionContext pos, MutableDouble mutableDouble, Aquifer.FluidStatus fluidLevel, Aquifer.FluidStatus fluidLevel2
    ) {
        int i = pos.blockY();
        BlockState blockState = fluidLevel.at(i);
        BlockState blockState2 = fluidLevel2.at(i);
        if ((!blockState.is(Blocks.LAVA) || !blockState2.is(Blocks.WATER)) && (!blockState.is(Blocks.WATER) || !blockState2.is(Blocks.LAVA))) {
            int j = Math.abs(fluidLevel.fluidLevel - fluidLevel2.fluidLevel);
            if (j == 0) {
                return 0.0;
            } else {
                double d = 0.5 * (double)(fluidLevel.fluidLevel + fluidLevel2.fluidLevel);
                final double q = aquiferExtracted$getQ(i, d, j);

                return aquiferExtracted$postCalculateDensity(pos, mutableDouble, q);
            }
        } else {
            return 2.0;
        }
    }

    private double c2me$calculateDensityModified(
            DensityFunction.FunctionContext pos, Aquifer.FluidStatus fluidLevel, Aquifer.FluidStatus fluidLevel2
    ) {
        int i = pos.blockY();
        BlockState blockState = fluidLevel.at(i);
        BlockState blockState2 = fluidLevel2.at(i);
        if ((!blockState.is(Blocks.LAVA) || !blockState2.is(Blocks.WATER)) && (!blockState.is(Blocks.WATER) || !blockState2.is(Blocks.LAVA))) {
            int j = Math.abs(fluidLevel.fluidLevel - fluidLevel2.fluidLevel);
            if (j == 0) {
                return 0.0;
            } else {
                double d = 0.5 * (double)(fluidLevel.fluidLevel + fluidLevel2.fluidLevel);
                final double q = aquiferExtracted$getQ(i, d, j);

                return aquiferExtracted$postCalculateDensityModified(pos, q);
            }
        } else {
            return 2.0;
        }
    }

    @Unique
    private double aquiferExtracted$postCalculateDensity(DensityFunction.FunctionContext pos, MutableDouble mutableDouble, double q) {
        double r;
        if (!(q < -2.0) && !(q > 2.0)) {
            double s = mutableDouble.getValue();
            if (Double.isNaN(s)) {
                double t = this.barrierNoise.compute(pos);
                mutableDouble.setValue(t);
                r = t;
            } else {
                r = s;
            }
        } else {
            r = 0.0;
        }

        return 2.0 * (r + q);
    }

    @Unique
    private double aquiferExtracted$postCalculateDensityModified(DensityFunction.FunctionContext pos, double q) {
        double r;
        if (!(q < -2.0) && !(q > 2.0)) {
            double s = this.c2me$mutableDoubleThingy;
            if (Double.isNaN(s)) {
                double t = this.barrierNoise.compute(pos);
                this.c2me$mutableDoubleThingy = t;
                r = t;
            } else {
                r = s;
            }
        } else {
            r = 0.0;
        }

        return 2.0 * (r + q);
    }

    @Unique
    private static double aquiferExtracted$getQ(double i, double d, double j) {
        double e = i + 0.5 - d;
        double f = j / 2.0;
        double o = f - Math.abs(e);
        double q;
        if (e > 0.0) {
            if (o > 0.0) {
                q = o / 1.5;
            } else {
                q = o / 2.5;
            }
        } else {
            double p = 3.0 + o;
            if (p > 0.0) {
                q = p / 3.0;
            } else {
                q = p / 10.0;
            }
        }
        return q;
    }

    /**
     * @author ishland
     * @reason optimize
     */
    @Overwrite
    private BlockState computeFluidType(int blockX, int blockY, int blockZ, Aquifer.FluidStatus defaultFluidLevel, int fluidLevel) {
        BlockState blockState = defaultFluidLevel.fluidType;
        if (fluidLevel <= -10 && fluidLevel != DimensionType.WAY_BELOW_MIN_Y && defaultFluidLevel.fluidType != Blocks.LAVA.defaultBlockState()) {
            int k = blockX >> 6; // floorDiv(blockX, 64)
            int l = Math.floorDiv(blockY, 40);
            int m = blockZ >> 6; // floorDiv(blockZ, 64)
            double d = this.lavaNoise.compute(new DensityFunction.SinglePointContext(k, l, m));
            if (Math.abs(d) > 0.3) {
                blockState = Blocks.LAVA.defaultBlockState();
            }
        }

        return blockState;
    }

}
