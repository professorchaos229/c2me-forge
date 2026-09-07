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

package com.ishland.c2me.opts.accel.gpu.common;

import com.google.common.collect.MapMaker;
import com.ishland.c2me.base.common.theinterface.IAquiferCellTable;
import com.ishland.c2me.base.mixin.access.IAquiferSamplerImpl;
import com.ishland.c2me.base.mixin.access.IChunkNoiseSampler;
import com.ishland.c2me.opts.accel.gpu.gen.InterpolatedGridNode;
import com.ishland.c2me.opts.accel.gpu.mixin.access.IBeardifierAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.INoiseChunkFillAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.IXoroshiroFactoryAccess;
import com.ishland.c2me.opts.accel.gpu.runtime.CLDevices;
import com.ishland.c2me.opts.accel.gpu.runtime.CLFillProgram;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ast.McToAst;
import com.ishland.c2me.opts.dfc.common.ast.misc.BeardifierNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.CacheLikeNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantNode;
import com.ishland.c2me.opts.dfc.common.ast.opto.OptoPasses;
import com.ishland.c2me.opts.dfc.common.ducks.NoiseRouterExtension;
import com.ishland.c2me.opts.dfc.common.gen.CacheLikeAsts;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.material.MaterialRuleList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The noise step's per-block decision, made on the GPU for a whole chunk at once.
 *
 * <p>Vanilla's fill loop asks, for each of a chunk's 180,000 blocks, what goes there: it
 * blends the interpolated densities, adds the structure beardifier, lets the aquifer turn
 * non-solid density into air, water or lava, and lets the ore veinifier turn solid stone into
 * ore. With the density corners already on the device, that loop was measured at half of all
 * worldgen CPU on a modded pack -- most of it the aquifer's nearest-cell search, which runs for
 * every air block above ground. The kernel in {@code fill.cl} does the same work per block,
 * and the loop keeps its shape: {@code getInterpolatedState} reads the answer out of the
 * result instead of computing it.
 *
 * <p>A chunk takes this route only when everything it needs is on the device. That is not a
 * fallback in the sense of a degraded mode: the CPU path is the definition of correct, and
 * this is an alternative route to the same numbers, checked block for block with
 * {@code -Dc2me.gpu.verifyFill=true}. The chunks that stay on the CPU are those a structure
 * reaches into, because the terrain adaptation around structure pieces is not on the device,
 * and a handful of shapes this does not model (a modified rule list, a legacy random source,
 * an aquifer without the optimised cell table).
 */
public final class GpuFill {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Bit in a result byte saying the aquifer wants a fluid tick scheduled at the block. */
    public static final int UPDATE_BIT = 16;

    /** Compare every GPU block against the CPU path and count the differences. */
    public static final boolean VERIFY = Boolean.getBoolean("c2me.gpu.verifyFill");

    private static final long REPORT_LIMIT = 16;

    /** Chunks between statistics lines in the log. */
    private static final int REPORT_EVERY = Math.max(1, Integer.getInteger("c2me.gpu.reportEvery", 512));
    /** Dispatch every chunk taken from the fill-ahead again and compare; a check of the prefetch paths. */
    private static final boolean VERIFY_AHEAD = Boolean.getBoolean("c2me.gpu.verifyAhead");
    private static final AtomicLong aheadCompared = new AtomicLong();
    private static final AtomicLong aheadMismatches = new AtomicLong();
    private static final AtomicLong aheadReported = new AtomicLong();

    private GpuFill() {
    }

    /** One chunk's decided blocks. */
    public static final class Result {
        private final byte[] codes;
        private final BlockState[] palette;
        private final int minX;
        private final int minZ;
        private final int minY;
        private final int height;
        /** Eight floats per block under verification; null otherwise. */
        final float[] debug;
        final RandomState randomState;
        /** Only under verification: the chunk's own beardifier, to compare against. */
        DensityFunctions.BeardifierOrMarker beardifier;

        Result(byte[] codes, BlockState[] palette, int minX, int minZ, int minY, int height,
               float[] debug, RandomState randomState) {
            this.codes = codes;
            this.palette = palette;
            this.minX = minX;
            this.minZ = minZ;
            this.minY = minY;
            this.height = height;
            this.debug = debug;
            this.randomState = randomState;
        }

        int indexOf(int x, int y, int z) {
            return ((x - this.minX) * 16 + (z - this.minZ)) * this.height + (y - this.minY);
        }

        /** The result byte at a block, or -1 for a block outside what was filled. */
        public int codeAt(int x, int y, int z) {
            int lx = x - this.minX;
            int lz = z - this.minZ;
            int iy = y - this.minY;
            if (((lx | lz) & ~15) != 0 || iy < 0 || iy >= this.height) return -1;
            return this.codes[(lx * 16 + lz) * this.height + iy] & 0xFF;
        }

        /** The block state a result byte names; null means the dimension's default block. */
        public BlockState state(int code) {
            return this.palette[code & 15];
        }

        /** One byte per block, column-major: {@code ((x * 16) + z) * height + y}. */
        public byte[] codes() {
            return this.codes;
        }

        /** States by result code; index 0 is null, standing for the dimension's default block. */
        public BlockState[] palette() {
            return this.palette;
        }

        public int minX() {
            return this.minX;
        }

        public int minZ() {
            return this.minZ;
        }

        public int minY() {
            return this.minY;
        }

        public int height() {
            return this.height;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Per-dimension programs

    private record Compiled(CLFillProgram program, AstNode[] gridOrder, BlockState[] palette,
                            com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.Spec surface) {
    }

    private static final Object UNCOMPILABLE = new Object();

    /** The dimension's compiled program, or null while it is not (yet, or ever) built. */
    static CLFillProgram programFor(RandomState randomState) {
        java.util.concurrent.CompletableFuture<Object> pending = PROGRAMS.get(randomState);
        if (pending == null) return null;
        Object entry = pending.getNow(null);
        return entry instanceof Compiled compiled ? compiled.program() : null;
    }

    /** The surface rules compiled into the dimension's program, or null. */
    static com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.Spec surfaceFor(RandomState randomState) {
        java.util.concurrent.CompletableFuture<Object> pending = PROGRAMS.get(randomState);
        if (pending == null) return null;
        Object entry = pending.getNow(null);
        return entry instanceof Compiled compiled ? compiled.surface() : null;
    }

    /** The states the fill's codes stand for, or null while the program is not built. */
    static BlockState[] paletteFor(RandomState randomState) {
        java.util.concurrent.CompletableFuture<Object> pending = PROGRAMS.get(randomState);
        if (pending == null) return null;
        Object entry = pending.getNow(null);
        return entry instanceof Compiled compiled ? compiled.palette() : null;
    }

    /**
     * One build per dimension, as a future so that the chunks arriving while it compiles wait
     * for it rather than falling back: a compile takes about two seconds, and the alternative
     * was the first couple of hundred chunks of every session on the CPU.
     */
    private static final Map<RandomState, java.util.concurrent.CompletableFuture<Object>> PROGRAMS =
            new MapMaker().weakKeys().makeMap();
    private static final ExecutorService COMPILER =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "C2ME GPU fill compiler");
                thread.setDaemon(true);
                return thread;
            });

    private static final AtomicLong gpuChunks = new AtomicLong();
    private static final AtomicLong cpuChunks = new AtomicLong();
    private static final Map<String, AtomicLong> skipped = new ConcurrentHashMap<>();
    private static final Set<String> warned = ConcurrentHashMap.newKeySet();

    private static final AtomicLong verified = new AtomicLong();
    private static final AtomicLong stateMismatches = new AtomicLong();
    private static final AtomicLong flagMismatches = new AtomicLong();
    private static final AtomicLong reported = new AtomicLong();
    private static final AtomicLong[] mismatchByX = new AtomicLong[16];
    private static final AtomicLong[] mismatchByZ = new AtomicLong[16];

    static {
        for (int i = 0; i < 16; i++) {
            mismatchByX[i] = new AtomicLong();
            mismatchByZ[i] = new AtomicLong();
        }
    }

    /**
     * Decides every block of the chunk on the device.
     *
     * @return the result, or null when this chunk takes the CPU path; the reason is counted
     *         and, where it is a surprise rather than an expected case, logged once
     */
    public static Result prepare(NoiseChunk chunk,
                                 List<NoiseChunk.NoiseInterpolator> interpolators,
                                 Map<net.minecraft.world.level.levelgen.DensityFunction,
                                         net.minecraft.world.level.levelgen.DensityFunction> wrapped,
                                 RandomState randomState,
                                 NoiseGeneratorSettings settings, int cellWidth, int cellHeight,
                                 int cellCountXZ, int cellCountY, int cellNoiseMinY,
                                 int firstCellX, int firstCellZ) {
        if (!Config.fillBlocks) return null;
        if (randomState == null || settings == null) return null;
        // A column sampler for a height query, not a chunk.
        if (cellCountXZ * cellWidth != 16) return null;
        if (interpolators.isEmpty()) return null;

        java.util.concurrent.CompletableFuture<Object> pending = PROGRAMS.get(randomState);
        if (pending == null) {
            pending = scheduleCompile(chunk, randomState, settings, cellWidth, cellHeight,
                    cellCountXZ, cellCountY, cellNoiseMinY);
        }
        Object entry;
        try {
            entry = pending.get(120, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return skip("program not ready", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return skip("interrupted waiting for the program", false);
        } catch (java.util.concurrent.ExecutionException e) {
            return skip("program could not be built", false);
        }
        if (entry == UNCOMPILABLE) return skip("program could not be built", false);
        Compiled compiled = (Compiled) entry;
        CLFillProgram.Shape shape = compiled.program().shape();

        int fillMinY = cellNoiseMinY * cellHeight;
        int fillHeight = cellCountY * cellHeight;
        int lattice = (cellCountXZ + 1) * (cellCountXZ + 1) * (cellCountY + 1);
        if (fillMinY != shape.fillMinY() || fillHeight != shape.fillHeight()
                || cellWidth != shape.cellWidth() || cellHeight != shape.cellHeight()
                || lattice != shape.gridStride()) {
            return skip("chunk shape differs from the compiled program", true);
        }
        // The kernel computes the corner lattice itself, in the graph order compiled into it.
        // This chunk must therefore present exactly those graphs, in that order -- true for
        // every chunk of a dimension, and worth checking rather than assuming.
        if (!matchesGridOrder(interpolators, wrapped, compiled.gridOrder())) {
            return skip("the chunk's interpolators differ from the compiled program", true);
        }

        IChunkNoiseSampler access = (IChunkNoiseSampler) chunk;
        DensityFunctions.BeardifierOrMarker beard = access.getBeardifying();
        int[] beardData = null;
        int pieceCount = 0;
        int junctionCount = 0;
        if (beard instanceof Beardifier beardifier) {
            if (rewindFailed) return skip("the beardifier's iterators do not rewind", false);
            if (hasEnhancedPieces(beardifier)) {
                return skip("a mod's own terrain adaptation in the chunk", false);
            }
            beardData = new int[CLFillProgram.BEARD_STRIDE];
            long counts = readBeardifier(beardifier, beardData);
            if (counts < 0) return skip("more structure pieces than the buffer holds", false);
            pieceCount = (int) (counts >>> 32);
            junctionCount = (int) counts;
            if (pieceCount == 0 && junctionCount == 0) beardData = null;
        } else if (beard != DensityFunctions.BeardifierMarker.INSTANCE) {
            return skip("unfamiliar beardifier " + beard.getClass().getName(), true);
        }

        NoiseChunk.BlockStateFiller rule = ((INoiseChunkFillAccess) chunk).c2me$blockStateRule();
        int expectedRules = settings.oreVeinsEnabled() ? 2 : 1;
        if (!(rule instanceof MaterialRuleList list) || list.materialRuleList().size() != expectedRules) {
            return skip("block state rules were modified by another mod", true);
        }

        int[] params = new int[CLFillProgram.PARAMS];
        params[0] = firstCellX * cellWidth;
        params[1] = firstCellZ * cellWidth;
        params[5] = pieceCount;
        params[6] = junctionCount;

        int[] cells = null;
        int[] cpuCells = null;
        Aquifer aquifer = chunk.aquifer();
        long[] seeds = new long[CLFillProgram.SEEDS];
        if (settings.isAquifersEnabled()) {
            if (!(aquifer instanceof IAquiferCellTable table) || !(aquifer instanceof IAquiferSamplerImpl impl)) {
                return skip("aquifer optimisation is off, so no cell table", true);
            }
            if (table.c2me$cellCount() != shape.cells()
                    || impl.getSizeX() != shape.gridSizeX() || impl.getSizeZ() != shape.gridSizeZ()) {
                return skip("aquifer grid differs from the compiled program", true);
            }
            NoiseSettings clamped = ((INoiseChunkFillAccess) chunk).c2me$noiseSettings();
            if (clamped.minY() != shape.noiseMinY() || clamped.height() != shape.noiseHeight()) {
                return skip("the chunk's noise range differs from the compiled program", true);
            }
            // The device computes the cells itself when the program was built for it; the
            // host table is then only built to check the device against.
            if (!shape.deviceCells() || VERIFY) {
                Aquifer.FluidPicker picker = impl.getFluidLevelSampler();
                Aquifer.FluidStatus sharedWater = picker.computeFluid(0, Integer.MAX_VALUE / 2, 0);
                Aquifer.FluidStatus sharedLava = picker.computeFluid(0, Integer.MIN_VALUE / 2, 0);
                int[] table1 = new int[table.c2me$cellCount() * 4];
                try {
                    if (!table.c2me$fillCellTable(table1, settings.defaultFluid(), sharedWater, sharedLava)) {
                        return skip("an aquifer cell holds a fluid this does not model", true);
                    }
                } catch (Throwable t) {
                    return warnOnce("computing the aquifer cells failed; chunk stays on CPU", t);
                }
                if (shape.deviceCells()) cpuCells = table1;
                else cells = table1;
            }
            if (shape.deviceCells()) {
                PositionalRandomFactory aquiferRandom = randomState.aquiferRandom();
                if (!(aquiferRandom instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory)) {
                    return skip("the aquifer uses a legacy random source", true);
                }
                IXoroshiroFactoryAccess seed = (IXoroshiroFactoryAccess) aquiferRandom;
                seeds[2] = seed.c2me$seedLo();
                seeds[3] = seed.c2me$seedHi();
            }
            params[2] = impl.getStartX();
            params[3] = impl.getStartY();
            params[4] = impl.getStartZ();
        }

        if (settings.oreVeinsEnabled()) {
            PositionalRandomFactory ore = randomState.oreRandom();
            if (!(ore instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory)) {
                return skip("ore veins use a legacy random source", true);
            }
            IXoroshiroFactoryAccess seed = (IXoroshiroFactoryAccess) ore;
            seeds[0] = seed.c2me$seedLo();
            seeds[1] = seed.c2me$seedHi();
        }

        byte[] out = null;
        float[] debug = VERIFY && shape.debug() ? new float[shape.blocks() * 8] : null;
        int[] deviceCells = null;
        // A chunk decided ahead is the same decision this would make: without a structure
        // beard the blocks from the structure step's prefetch, with one the blocks from the
        // prefetch that ran with this very beard after the references step.
        if (shape.deviceCells() && !VERIFY) {
            GpuColumns.Entry ahead = GpuColumns.take(randomState, firstCellX * cellWidth >> 4,
                    firstCellZ * cellWidth >> 4, beardData);
            if (ahead != null) {
                out = ahead.codes();
                deviceCells = ahead.cells();
                ahead.release();
                if (VERIFY_AHEAD) {
                    // The step's own dispatch, compared block for block with what was taken.
                    byte[] own = new byte[shape.blocks()];
                    int[] ownCells = new int[Math.max(1, shape.cells()) * 4];
                    compiled.program().evaluate(params, seeds, cells, beardData, own, null, ownCells, null);
                    int bad = 0;
                    for (int i = 0; i < own.length; i++) if (own[i] != out[i]) bad++;
                    aheadCompared.addAndGet(own.length);
                    aheadMismatches.addAndGet(bad);
                    if (bad > 0 && aheadReported.getAndIncrement() < 8) {
                        LOGGER.warn("fill taken ahead differs in {} blocks at chunk {} {} (beard {})",
                                bad, firstCellX * cellWidth >> 4, firstCellZ * cellWidth >> 4, beardData != null);
                    }
                }
            }
        }
        if (out == null) {
            out = new byte[shape.blocks()];
            if (shape.deviceCells() && (cpuCells != null || aquifer instanceof IAquiferCellTable)) {
                deviceCells = new int[Math.max(1, shape.cells()) * 4];
            }
            try {
                compiled.program().evaluate(params, seeds, cells, beardData, out, debug, deviceCells, null);
            } catch (Throwable t) {
                return warnOnce("GPU block fill failed; this chunk and any others fall back to CPU", t);
            }
            if (cpuCells != null) verifyCells(cpuCells, deviceCells, params);
        }
        // The cells the device decided become the CPU aquifer's answers: the carvers probe it
        // for every block they carve, and would otherwise recompute all of them.
        if (deviceCells != null && shape.deviceCells() && aquifer instanceof IAquiferCellTable table) {
            Aquifer.FluidPicker picker = ((IAquiferSamplerImpl) aquifer).getFluidLevelSampler();
            table.c2me$seedCellTable(deviceCells, settings.defaultFluid(),
                    picker.computeFluid(0, Integer.MAX_VALUE / 2, 0),
                    picker.computeFluid(0, Integer.MIN_VALUE / 2, 0));
        }
        long done = gpuChunks.incrementAndGet();
        // The corner program used to log the device's statistics every few hundred chunks; with
        // the fill taking every chunk it never runs, and a run without a single stats line is
        // a run whose device time cannot be explained afterwards.
        if (done % REPORT_EVERY == 0) LOGGER.info("{}", describe());
        Result result = new Result(out, compiled.palette(), params[0], params[1], fillMinY,
                fillHeight, debug, randomState);
        if (VERIFY) result.beardifier = beard;
        return result;
    }

    /**
     * Whether the chunk's interpolators are the graphs the program was built around, in order.
     *
     * <p>Compared by identity of the recorded graph, which is one object per density function
     * for the lifetime of the dimension -- the same key the program cache uses.
     */
    private static boolean matchesGridOrder(List<NoiseChunk.NoiseInterpolator> interpolators,
                                            Map<net.minecraft.world.level.levelgen.DensityFunction,
                                                    net.minecraft.world.level.levelgen.DensityFunction> wrapped,
                                            AstNode[] order) {
        if (interpolators.size() != order.length) return false;
        for (int i = 0; i < order.length; i++) {
            if (InterpolatorGrids.rawGraphOf(interpolators.get(i), wrapped) != order[i]) {
                return false;
            }
        }
        return true;
    }

    private static final AtomicLong uncovered = new AtomicLong();

    /**
     * A block the fill result did not cover, which should be impossible.
     *
     * <p>Once the fill covers a chunk, the interpolation loop is skipped for it, so a block that
     * misses the result would be interpolated from slices nobody filled -- silently wrong terrain
     * rather than a crash. Nothing here can repair that; the point is that it stops being silent.
     */
    public static void reportUncoveredBlock(int x, int y, int z) {
        if (uncovered.getAndIncrement() == 0) {
            LOGGER.error("Block ({}, {}, {}) was not covered by the GPU fill result for its "
                    + "chunk. Terrain there is unreliable. Please report this with the world "
                    + "seed and datapacks; disable vanillaWorldGenOptimizations.gpuFillBlocks "
                    + "to work around it.", x, y, z);
        }
    }

    public static long uncoveredBlocks() {
        return uncovered.get();
    }

    private static Result skip(String reason, boolean surprising) {
        cpuChunks.incrementAndGet();
        skipped.computeIfAbsent(reason, unused -> new AtomicLong()).incrementAndGet();
        if (surprising && warned.add(reason)) {
            LOGGER.info("Block fill stays on the CPU for some chunks: {}", reason);
        }
        return null;
    }

    private static Result warnOnce(String message, Throwable t) {
        cpuChunks.incrementAndGet();
        skipped.computeIfAbsent(message, unused -> new AtomicLong()).incrementAndGet();
        if (warned.add(message)) LOGGER.warn(message, t);
        return null;
    }

    // ---------------------------------------------------------------------------------------
    // Beardifier emptiness, including what YUNG's API adds to it

    private static final MethodHandle YUNG_RIGIDS;
    private static final MethodHandle YUNG_JUNCTIONS;
    private static final Class<?> YUNG_DATA;

    static {
        Class<?> data = null;
        MethodHandle rigids = null;
        MethodHandle junctions = null;
        try {
            data = Class.forName(
                    "com.yungnickyoung.minecraft.yungsapi.world.structure.terrainadaptation.beardifier.EnhancedBeardifierData",
                    false, Beardifier.class.getClassLoader());
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            rigids = lookup.findVirtual(data, "getEnhancedRigidIterator",
                    MethodType.methodType(ObjectListIterator.class));
            junctions = lookup.findVirtual(data, "getEnhancedJunctionIterator",
                    MethodType.methodType(ObjectListIterator.class));
        } catch (Throwable ignored) {
            data = null;
            rigids = null;
            junctions = null;
        }
        YUNG_DATA = data;
        YUNG_RIGIDS = rigids;
        YUNG_JUNCTIONS = junctions;
    }

    /**
     * Copies the chunk's structure pieces and jigsaw junctions into the kernel's layout.
     *
     * <p>Both live in iterators that vanilla's {@code compute} walks and then rewinds, so
     * reading them here is the same traversal, followed by the same rewind. Order is preserved
     * because the beard contributions are summed in floating point, where it is part of the
     * answer.
     *
     * @return the piece count in the high half and the junction count in the low half, or -1
     *         when the chunk holds more than the buffer was sized for
     */
    public static long readBeardifier(Beardifier beardifier, int[] out) {
        IBeardifierAccess access = (IBeardifierAccess) beardifier;
        int pieces = 0;
        ObjectListIterator<Beardifier.Rigid> pieceIterator = access.c2me$pieces();
        if (pieceIterator != null) {
            while (pieceIterator.hasNext()) {
                Beardifier.Rigid rigid = pieceIterator.next();
                if (pieces >= CLFillProgram.MAX_PIECES) {
                    rewind(pieceIterator, pieces + 1, "pieces");
                    return -1L;
                }
                BoundingBox box = rigid.box();
                int at = pieces * 8;
                out[at] = box.minX();
                out[at + 1] = box.minY();
                out[at + 2] = box.minZ();
                out[at + 3] = box.maxX();
                out[at + 4] = box.maxY();
                out[at + 5] = box.maxZ();
                out[at + 6] = rigid.terrainAdjustment().ordinal();
                out[at + 7] = rigid.groundLevelDelta();
                pieces++;
            }
            rewind(pieceIterator, pieces, "pieces");
        }

        int junctions = 0;
        int base = CLFillProgram.MAX_PIECES * 8;
        ObjectListIterator<JigsawJunction> junctionIterator = access.c2me$junctions();
        if (junctionIterator != null) {
            while (junctionIterator.hasNext()) {
                JigsawJunction junction = junctionIterator.next();
                if (junctions >= CLFillProgram.MAX_JUNCTIONS) {
                    rewind(junctionIterator, junctions + 1, "junctions");
                    return -1L;
                }
                int at = base + junctions * 3;
                out[at] = junction.getSourceX();
                out[at + 1] = junction.getSourceGroundY();
                out[at + 2] = junction.getSourceZ();
                junctions++;
            }
            rewind(junctionIterator, junctions, "junctions");
        }
        return ((long) pieces << 32) | (junctions & 0xFFFFFFFFL);
    }

    /**
     * Puts an iterator back where it was found, and says so if it will not go.
     *
     * <p>Reading the beardifier means walking iterators the game is about to walk itself, so
     * every traversal here has to be undone exactly. Vanilla rewinds with
     * {@code back(Integer.MAX_VALUE)}; this rewinds by the number of steps actually taken,
     * which is the same thing for a well-behaved iterator and safe for one that is not.
     */
    private static void rewind(ObjectListIterator<?> iterator, int steps, String what) {
        if (steps <= 0) return;
        iterator.back(steps);
        // Judged by where the iterator ends up, not by what back() reports: fastutil's own
        // list iterator rewinds correctly and still returns a count one short, and reading that
        // count as a failure took a whole run to notice.
        int index;
        try {
            index = iterator.nextIndex();
        } catch (Throwable t) {
            index = iterator.hasNext() ? 0 : -1;
        }
        if (index != 0) {
            if (warned.add("rewind-" + what)) {
                LOGGER.warn("The chunk's beardifier {} iterator would not rewind: it sits at {}"
                                + " after {} steps back (class {}); chunks with structures stay"
                                + " on the CPU",
                        what, index, steps, iterator.getClass().getName());
            }
            rewindFailed = true;
        }
    }

    /** Set once if an iterator refused to rewind; from then on no chunk risks it. */
    public static volatile boolean rewindFailed = false;

    /**
     * Whether a mod has added terrain adaptation of its own to this chunk.
     *
     * <p>YUNG's API carries a second pair of iterators through a mixin, with adaptation shapes
     * the kernel does not implement. A chunk holding any stays on the CPU; the check is by
     * reflection so the class is only touched when the mod is installed.
     */
    public static boolean hasEnhancedPieces(Beardifier beardifier) {
        if (YUNG_DATA == null || !YUNG_DATA.isInstance(beardifier)) return false;
        try {
            ObjectListIterator<?> rigids = (ObjectListIterator<?>) YUNG_RIGIDS.invoke(beardifier);
            ObjectListIterator<?> enhanced = (ObjectListIterator<?>) YUNG_JUNCTIONS.invoke(beardifier);
            // hasNext() alone, so nothing is consumed and nothing needs rewinding.
            return (rigids != null && rigids.hasNext())
                    || (enhanced != null && enhanced.hasNext());
        } catch (Throwable t) {
            if (warned.add("yung")) {
                LOGGER.warn("Could not inspect YUNG's beardifier data; chunks with it stay on CPU", t);
            }
            return true;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Building the program for a dimension

    private static java.util.concurrent.CompletableFuture<Object> scheduleCompile(
            NoiseChunk chunk, RandomState randomState, NoiseGeneratorSettings settings,
            int cellWidth, int cellHeight, int cellCountXZ, int cellCountY, int cellNoiseMinY) {
        CLDevices.DeviceInfo device = GpuBackend.device();
        if (device == null) {
            return PROGRAMS.computeIfAbsent(randomState,
                    unused -> java.util.concurrent.CompletableFuture.completedFuture(UNCOMPILABLE));
        }
        // Everything the shape needs is read now, on the worker, so the compiler thread holds
        // no reference to the chunk.
        int cells = 0;
        int gridSizeX = 0;
        int gridSizeZ = 0;
        if (settings.isAquifersEnabled()) {
            Aquifer aquifer = chunk.aquifer();
            if (aquifer instanceof IAquiferCellTable table && aquifer instanceof IAquiferSamplerImpl impl) {
                cells = table.c2me$cellCount();
                gridSizeX = impl.getSizeX();
                gridSizeZ = impl.getSizeZ();
            }
        }
        boolean fluidIsWater = settings.defaultFluid().is(Blocks.WATER);
        NoiseSettings clamped = ((INoiseChunkFillAccess) chunk).c2me$noiseSettings();
        // The cell kernels derive each cell's random point the way the aquifer's positional
        // random does, which only a Xoroshiro factory spells the way they spell it.
        boolean deviceCells = Config.deviceCells && settings.isAquifersEnabled()
                && randomState.aquiferRandom() instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory;
        CLFillProgram.Shape partial = new CLFillProgram.Shape(0, cellCountXZ + 1, cellCountY + 1,
                cellWidth, cellHeight, cellNoiseMinY * cellHeight, cellCountY * cellHeight,
                settings.oreVeinsEnabled() ? 2 : 1, settings.isAquifersEnabled(), cells,
                gridSizeX, gridSizeZ, settings.seaLevel(), Math.min(-54, settings.seaLevel()),
                fluidIsWater, settings.oreVeinsEnabled(), VERIFY,
                clamped.minY(), clamped.height(), DimensionType.WAY_BELOW_MIN_Y, deviceCells, 0, 0,
                false, 0);
        BlockState[] palette = new BlockState[]{
                null,
                Blocks.AIR.defaultBlockState(),
                settings.defaultFluid(),
                Blocks.LAVA.defaultBlockState(),
                Blocks.COPPER_ORE.defaultBlockState(),
                Blocks.RAW_COPPER_BLOCK.defaultBlockState(),
                Blocks.GRANITE.defaultBlockState(),
                Blocks.DEEPSLATE_IRON_ORE.defaultBlockState(),
                Blocks.RAW_IRON_BLOCK.defaultBlockState(),
                Blocks.TUFF.defaultBlockState(),
                null, null, null, null, null, null
        };
        // computeIfAbsent so that concurrent first chunks share one build; the shape and
        // palette are captured here, on the worker, so the compiler holds no chunk.
        return PROGRAMS.computeIfAbsent(randomState, unused ->
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    long began = System.nanoTime();
                    try {
                        Compiled compiled = build(device, randomState, partial, palette, settings.surfaceRule());
                        if (compiled != null) {
                            LOGGER.info("block fill compiled for the GPU in {} ms",
                                    (System.nanoTime() - began) / 1_000_000);
                            return compiled;
                        }
                        return UNCOMPILABLE;
                    } catch (Throwable t) {
                        LOGGER.warn("block fill could not be built; staying on the CPU", t);
                        return UNCOMPILABLE;
                    }
                }, COMPILER));
    }

    private static Compiled build(CLDevices.DeviceInfo device, RandomState randomState,
                                  CLFillProgram.Shape partial, BlockState[] palette,
                                  net.minecraft.world.level.levelgen.SurfaceRules.RuleSource surfaceRule) {
        NoiseRouter original = ((NoiseRouterExtension) (Object) randomState.router())
                .c2me$getOriginalNoiseRouter();
        if (original == null) {
            LOGGER.info("Block fill stays on CPU: the density function compiler kept no original router");
            return null;
        }
        List<AstNode> gridOrder = new ArrayList<>();
        List<AstNode> roots = new ArrayList<>();
        roots.add(rewrite(McToAst.toAst(original.finalDensity()), gridOrder));
        // Only what every block needs goes in the fused root. The barrier and the two vein
        // functions that carry their own noise are emitted as separate functions the kernel
        // calls from inside the branch that wants them, because vanilla reaches them for a
        // small fraction of blocks and evaluating them everywhere cost more than the aquifer.
        java.util.Map<String, AstNode> lazy = new java.util.LinkedHashMap<>();
        lazy.put("c2me_fill_barrier", rewrite(McToAst.toAst(original.barrierNoise()), gridOrder));
        if (partial.veins()) {
            roots.add(rewrite(McToAst.toAst(original.veinToggle()), gridOrder));
            lazy.put("c2me_fill_ridged", rewrite(McToAst.toAst(original.veinRidged()), gridOrder));
            lazy.put("c2me_fill_gap", rewrite(McToAst.toAst(original.veinGap()), gridOrder));
        }
        boolean deviceCells = partial.deviceCells();
        List<AstNode> walkColumnRoots = new ArrayList<>();
        if (deviceCells) {
            // Everything the aquifer decides a cell from. None of these should interpolate;
            // one that did would need the chunk's grids, which the cell kernels do not have,
            // so the cells go back to the host in that case rather than read garbage.
            int gridsBefore = gridOrder.size();
            java.util.Map<String, AstNode> aquiferGraphs = new java.util.LinkedHashMap<>();
            aquiferGraphs.put("c2me_fill_initial_density", hoistFlatCaches(
                    rewrite(McToAst.toAst(original.initialDensityWithoutJaggedness()), gridOrder),
                    walkColumnRoots));
            aquiferGraphs.put("c2me_fill_floodedness",
                    rewrite(McToAst.toAst(original.fluidLevelFloodednessNoise()), gridOrder));
            aquiferGraphs.put("c2me_fill_spread",
                    rewrite(McToAst.toAst(original.fluidLevelSpreadNoise()), gridOrder));
            aquiferGraphs.put("c2me_fill_lava", rewrite(McToAst.toAst(original.lavaNoise()), gridOrder));
            aquiferGraphs.put("c2me_fill_erosion", rewrite(McToAst.toAst(original.erosion()), gridOrder));
            aquiferGraphs.put("c2me_fill_depth", rewrite(McToAst.toAst(original.depth()), gridOrder));
            if (gridOrder.size() != gridsBefore) {
                LOGGER.info("Aquifer cells stay on the host: an aquifer density function interpolates");
                while (gridOrder.size() > gridsBefore) gridOrder.remove(gridOrder.size() - 1);
                deviceCells = false;
                walkColumnRoots.clear();
            } else {
                lazy.putAll(aquiferGraphs);
            }
        }
        List<AstNode> optimisedColumns = new ArrayList<>(walkColumnRoots.size());
        for (AstNode column : walkColumnRoots) optimisedColumns.add(OptoPasses.optimizeOCL(column).optimized());
        List<AstNode> optimised = new ArrayList<>(roots.size());
        for (AstNode root : roots) optimised.add(OptoPasses.optimizeOCL(root).optimized());
        java.util.Map<String, AstNode> optimisedLazy = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, AstNode> entry : lazy.entrySet()) {
            optimisedLazy.put(entry.getKey(), OptoPasses.optimizeOCL(entry.getValue()).optimized());
        }

        // The corner graphs' flat caches are hoisted the same way the walk's are, with one
        // slot table shared across all of them: the offset and factor splines appear in several
        // interpolated graphs and are computed once per corner column for all of them.
        List<AstNode> cornerRoots = new ArrayList<>(gridOrder.size());
        List<AstNode> cornerColumnRoots = new ArrayList<>();
        java.util.IdentityHashMap<Object, Integer> cornerSlots = new java.util.IdentityHashMap<>();
        for (AstNode raw : gridOrder) {
            cornerRoots.add(OptoPasses.optimizeOCL(hoistFlatCaches(raw, cornerColumnRoots, cornerSlots)).optimized());
        }
        List<AstNode> optimisedCornerColumns = new ArrayList<>(cornerColumnRoots.size());
        for (AstNode column : cornerColumnRoots) optimisedCornerColumns.add(OptoPasses.optimizeOCL(column).optimized());
        // The six climate graphs the biome step samples, hoisted like the others. None of them
        // interpolates; one that did would leave the biomes on the CPU.
        List<AstNode> climateRoots = new ArrayList<>();
        List<AstNode> climateColumnRoots = new ArrayList<>();
        boolean biomes = Config.biomes;
        if (biomes) {
            int gridsBefore = gridOrder.size();
            java.util.IdentityHashMap<Object, Integer> climateSlots = new java.util.IdentityHashMap<>();
            List<AstNode> rawClimate = List.of(
                    McToAst.toAst(original.temperature()), McToAst.toAst(original.vegetation()),
                    McToAst.toAst(original.continents()), McToAst.toAst(original.erosion()),
                    McToAst.toAst(original.depth()), McToAst.toAst(original.ridges()));
            for (AstNode raw : rawClimate) {
                climateRoots.add(OptoPasses.optimizeOCL(
                        hoistFlatCaches(rewrite(raw, gridOrder), climateColumnRoots, climateSlots)).optimized());
            }
            if (gridOrder.size() != gridsBefore) {
                LOGGER.info("Biomes stay on the CPU: a climate density function interpolates");
                while (gridOrder.size() > gridsBefore) gridOrder.remove(gridOrder.size() - 1);
                climateRoots.clear();
                climateColumnRoots.clear();
                biomes = false;
            } else {
                climateColumnRoots.replaceAll(column -> OptoPasses.optimizeOCL(column).optimized());
            }
        }
        // The surface rules, compiled against the chunk's range and the generation context.
        // Both are taken to be the clamped noise range, which they are whenever the dimension
        // covers its noise; the surface step checks the real values and declines otherwise.
        com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.Spec surface = null;
        if (Config.surface && deviceCells) {
            surface = com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.compile(surfaceRule, randomState,
                    partial.noiseMinY(), partial.noiseHeight(), partial.noiseMinY(), partial.noiseHeight());
        } else if (Config.surface) {
            LOGGER.info("Surface stays on CPU: it needs the aquifer cells on the device");
        }
        CLFillProgram.Shape shape = new CLFillProgram.Shape(gridOrder.size(), partial.gridSide(),
                partial.gridHeight(), partial.cellWidth(), partial.cellHeight(), partial.fillMinY(),
                partial.fillHeight(), partial.roots(), partial.aquifers(), partial.cells(),
                partial.gridSizeX(), partial.gridSizeZ(), partial.seaLevel(), partial.lavaCutoff(),
                partial.fluidIsWater(), partial.veins(), partial.debug(), partial.noiseMinY(),
                partial.noiseHeight(), partial.wayBelowMinY(), deviceCells, optimisedColumns.size(),
                optimisedCornerColumns.size(), biomes, climateColumnRoots.size());
        // The lattice the fill interpolates between is computed by the same program, from the
        // very graphs the interpolated markers stood for.
        CLFillProgram program = CLFillProgram.compile(device, optimised, optimisedLazy,
                cornerRoots, optimisedColumns, optimisedCornerColumns, climateRoots, climateColumnRoots,
                shape, IBeardifierAccess.c2me$beardKernel(), surface);
        if (program == null) return null;
        return new Compiled(program, gridOrder.toArray(new AstNode[0]), palette, surface);
    }

    /**
     * Replaces what the outer graph cannot evaluate pointwise.
     *
     * <p>Every {@code interpolated} marker becomes a slot in the block's interpolated values,
     * numbered in order of first appearance; the recorded graph behind the marker is the key,
     * and the same object is what a chunk's interpolators report, so the host can upload grids
     * in slot order. The beardifier becomes zero, which is exactly its value in every chunk this
     * path accepts.
     */
    private static AstNode rewrite(AstNode root, List<AstNode> gridOrder) {
        return root.transform(node -> {
            if (node instanceof BeardifierNode) return new ConstantNode(0.0);
            if (node instanceof CacheLikeNode cache && isInterpolated(cache)) {
                AstNode raw = CacheLikeAsts.get(cache.getCacheLike());
                if (raw == null) {
                    throw new IllegalStateException("an interpolated marker has no recorded graph");
                }
                int index = -1;
                for (int i = 0; i < gridOrder.size(); i++) {
                    if (gridOrder.get(i) == raw) {
                        index = i;
                        break;
                    }
                }
                if (index < 0) {
                    gridOrder.add(raw);
                    index = gridOrder.size() - 1;
                }
                return new InterpolatedGridNode(index);
            }
            return node;
        });
    }

    /**
     * Lifts every flat-cached sub-graph out of a graph into its own root.
     *
     * <p>A {@code flat_cache} evaluates its contents once per quart column, at y = 0, and for
     * the initial density that is where nearly all the work is -- the continents, erosion and
     * ridge noises and the splines over them. The surface walk evaluates the graph at every row
     * of a column, so left in place they would be evaluated 97 times for one answer. Each one
     * becomes a slot the graph reads, numbered in the order they are met, and the returned
     * roots compute the slots; a kernel runs the roots once per column and the graph once per
     * row. The slot is read through the same interp array the fill's corner blends use, since a
     * flat cache is the same kind of thing: a value decided before the graph runs.
     *
     * <p>Transformation is bottom-up, so a flat cache nested in another's sub-graph takes the
     * lower slot and the outer root reads it -- which works because the kernel hands the column
     * function its own output array as the input too.
     */
    private static AstNode hoistFlatCaches(AstNode root, List<AstNode> columns) {
        return hoistFlatCaches(root, columns, new java.util.IdentityHashMap<>());
    }

    /** As above, with the slot table shared between several roots of one column function. */
    private static AstNode hoistFlatCaches(AstNode root, List<AstNode> columns,
                                           java.util.IdentityHashMap<Object, Integer> slots) {
        return root.transform(node -> {
            if (node instanceof CacheLikeNode cache && isFlatCache(cache)) {
                Integer slot = slots.get(cache.getCacheLike());
                if (slot == null) {
                    slot = columns.size();
                    slots.put(cache.getCacheLike(), slot);
                    columns.add(cache);
                }
                return new InterpolatedGridNode(slot);
            }
            return node;
        });
    }

    private static boolean isFlatCache(CacheLikeNode node) {
        Object cache = node.getCacheLike();
        if (cache instanceof DensityFunctions.Marker marker) {
            return marker.type() == DensityFunctions.Marker.Type.FlatCache;
        }
        return cache instanceof NoiseChunk.FlatCache;
    }

    private static boolean isInterpolated(CacheLikeNode node) {
        Object cache = node.getCacheLike();
        if (cache instanceof DensityFunctions.Marker marker) {
            return marker.type() == DensityFunctions.Marker.Type.Interpolated;
        }
        return cache instanceof NoiseChunk.NoiseInterpolator;
    }

    // ---------------------------------------------------------------------------------------
    // Verification and reporting

    private static final AtomicLong cellsCompared = new AtomicLong();
    private static final AtomicLong cellPointsDiffer = new AtomicLong();
    private static final AtomicLong cellLevelsDiffer = new AtomicLong();
    private static final AtomicLong cellTypesDiffer = new AtomicLong();
    private static final AtomicLong cellIdentitiesDiffer = new AtomicLong();
    private static final AtomicLong cellsReported = new AtomicLong();

    /**
     * Compares the cells the device computed with the host's table for the same chunk.
     *
     * <p>The random point must agree exactly -- it is integer arithmetic. The fluid level is a
     * threshold decision over noise, so in single precision it may differ where the noise sits
     * within a rounding error of the threshold; that is the same divergence the fill's own
     * verification measures, and it is counted separately from the point.
     */
    private static void verifyCells(int[] cpu, int[] gpu, int[] params) {
        int n = cpu.length / 4;
        for (int i = 0; i < n; i++) {
            cellsCompared.incrementAndGet();
            boolean point = cpu[i * 4] != gpu[i * 4] || cpu[i * 4 + 1] != gpu[i * 4 + 1]
                    || cpu[i * 4 + 2] != gpu[i * 4 + 2];
            int pc = cpu[i * 4 + 3];
            int pg = gpu[i * 4 + 3];
            boolean level = (pc >> 3) != (pg >> 3);
            boolean type = (pc & 1) != (pg & 1);
            boolean identity = ((pc >> 1) & 3) != ((pg >> 1) & 3);
            if (!point && !level && !type && !identity) continue;
            if (point) cellPointsDiffer.incrementAndGet();
            if (level) cellLevelsDiffer.incrementAndGet();
            if (type) cellTypesDiffer.incrementAndGet();
            if (identity) cellIdentitiesDiffer.incrementAndGet();
            if (cellsReported.getAndIncrement() < REPORT_LIMIT) {
                LOGGER.error("GPU/CPU aquifer cell mismatch, chunk at ({}, {}), cell {}: cpu ({}, {}, {}) level {} type {} id {}; gpu ({}, {}, {}) level {} type {} id {}",
                        params[0], params[1], i,
                        cpu[i * 4], cpu[i * 4 + 1], cpu[i * 4 + 2], pc >> 3, pc & 1, (pc >> 1) & 3,
                        gpu[i * 4], gpu[i * 4 + 1], gpu[i * 4 + 2], pg >> 3, pg & 1, (pg >> 1) & 3);
            }
        }
    }

    /**
     * Compares one block's GPU decision with what the CPU path just produced.
     *
     * <p>The fluid-tick flag is compared only where it can matter: the fill loop reads it only
     * for blocks it places that carry a fluid.
     */
    public static void verify(Result fill, int code, BlockState cpuState, boolean cpuFlag,
                              int x, int y, int z) {
        verified.incrementAndGet();
        BlockState gpuState = fill.state(code);
        boolean gpuFlag = (code & UPDATE_BIT) != 0;
        boolean stateDiffers = gpuState != cpuState;
        boolean flagMatters = cpuState != null && !cpuState.getFluidState().isEmpty();
        boolean flagDiffers = flagMatters && gpuFlag != cpuFlag;
        if (!stateDiffers && !flagDiffers) return;
        if (stateDiffers) stateMismatches.incrementAndGet();
        if (flagDiffers) flagMismatches.incrementAndGet();
        mismatchByX[x & 15].incrementAndGet();
        mismatchByZ[z & 15].incrementAndGet();
        if (reported.getAndIncrement() < REPORT_LIMIT) {
            LOGGER.error("GPU/CPU block mismatch at ({}, {}, {}): gpu={} cpu={} gpuTick={} cpuTick={}{}",
                    x, y, z, name(gpuState), name(cpuState), gpuFlag, cpuFlag, detail(fill, x, y, z));
        }
    }

    /** The kernel's intermediate values for the block, and the CPU's where they are comparable. */
    private static String detail(Result fill, int x, int y, int z) {
        if (fill.debug == null) return "";
        try {
            int base = fill.indexOf(x, y, z) * 8;
            float[] d = fill.debug;
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(" | gpu density=%.9g toggle=%.6g beard=%.9g counts=%.0f r=%.6g/%.6g/%.6g",
                    d[base], d[base + 1], d[base + 2], d[base + 3], d[base + 4], d[base + 5], d[base + 6]));
            if (fill.beardifier != null) {
                double cpuBeard = fill.beardifier.compute(
                        new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, y, z));
                sb.append(String.format(" | cpu beard=%.9g", cpuBeard));
            }
            if (fill.beardifier instanceof Beardifier b) {
                IBeardifierAccess access = (IBeardifierAccess) b;
                ObjectListIterator<Beardifier.Rigid> it = access.c2me$pieces();
                sb.append(" | pieces");
                while (it != null && it.hasNext()) {
                    Beardifier.Rigid r = it.next();
                    BoundingBox box = r.box();
                    sb.append(String.format(" [%d..%d,%d..%d,%d..%d %s d=%d]",
                            box.minX(), box.maxX(), box.minY(), box.maxY(), box.minZ(), box.maxZ(),
                            r.terrainAdjustment(), r.groundLevelDelta()));
                }
                if (it != null) it.back(Integer.MAX_VALUE);
                ObjectListIterator<JigsawJunction> jt = access.c2me$junctions();
                sb.append(" | junctions");
                while (jt != null && jt.hasNext()) {
                    JigsawJunction j = jt.next();
                    sb.append(String.format(" [%d,%d,%d]",
                            j.getSourceX(), j.getSourceGroundY(), j.getSourceZ()));
                }
                if (jt != null) jt.back(Integer.MAX_VALUE);
            }
            RandomState rs = fill.randomState;
            if (rs != null) {
                net.minecraft.util.RandomSource random = rs.oreRandom().at(x, y, z);
                float c1 = random.nextFloat();
                float c2 = random.nextFloat();
                float c3 = random.nextFloat();
                double gap = rs.router().veinGap().compute(
                        new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, y, z));
                sb.append(String.format(" | cpu gap=%.6g r=%.6g/%.6g/%.6g", gap, c1, c2, c3));
            }
            return sb.toString();
        } catch (Throwable t) {
            return " | (detail unavailable: " + t + ")";
        }
    }

    private static String name(BlockState state) {
        return state == null ? "default" : state.toString();
    }

    public static String describe() {
        long gpu = gpuChunks.get();
        long cpu = cpuChunks.get();
        if (gpu + cpu == 0) return "block fill: no chunks yet";
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("block fill: %d chunks on GPU, %d on CPU (%.1f%%)",
                gpu, cpu, 100.0 * gpu / (gpu + cpu)));
        if (!skipped.isEmpty()) {
            sb.append(" [");
            boolean first = true;
            for (Map.Entry<String, AtomicLong> entry : skipped.entrySet()) {
                if (!first) sb.append("; ");
                first = false;
                sb.append(entry.getKey()).append(": ").append(entry.getValue().get());
            }
            sb.append(']');
        }
        for (java.util.concurrent.CompletableFuture<Object> future : PROGRAMS.values()) {
            Object done = future.getNow(null);
            if (done instanceof Compiled compiled) sb.append("; ").append(compiled.program().describeStats());
        }
        sb.append(BulkFill.describe());
        if (VERIFY_AHEAD) {
            sb.append(String.format("; ahead verification: %d blocks compared, %d differ",
                    aheadCompared.get(), aheadMismatches.get()));
        }
        sb.append(GpuColumns.describe());
        sb.append(GpuBiomes.describe());
        sb.append(GpuSurface.describe());
        long missed = uncovered.get();
        if (missed > 0) sb.append("; ").append(missed).append(" BLOCKS NOT COVERED");
        if (VERIFY) {
            sb.append(String.format("; verification: %d blocks compared, %d states differ, %d fluid ticks differ",
                    verified.get(), stateMismatches.get(), flagMismatches.get()));
            if (cellsCompared.get() > 0) {
                sb.append(String.format("; aquifer cells: %d compared, %d points differ, %d levels differ, %d types differ, %d identities differ",
                        cellsCompared.get(), cellPointsDiffer.get(), cellLevelsDiffer.get(),
                        cellTypesDiffer.get(), cellIdentitiesDiffer.get()));
            }
            if (stateMismatches.get() + flagMismatches.get() > 0) {
                sb.append("; by x:");
                for (AtomicLong c : mismatchByX) sb.append(' ').append(c.get());
                sb.append("; by z:");
                for (AtomicLong c : mismatchByZ) sb.append(' ').append(c.get());
            }
        }
        return sb.toString();
    }
}
