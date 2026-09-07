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

package com.ishland.c2me.opts.accel.gpu.runtime;

import com.ishland.c2me.opts.accel.gpu.gen.CLBlendedTable;
import com.ishland.c2me.opts.accel.gpu.gen.CLGenContext;
import com.ishland.c2me.opts.accel.gpu.gen.CLKernelGen;
import com.ishland.c2me.opts.accel.gpu.gen.CLNoiseTable;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import org.lwjgl.opencl.CL10;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * A compiled block-fill program: the outer density graphs of a dimension plus the hand-written
 * fill kernel, ready to decide every block of a chunk in one dispatch.
 *
 * <p>Where {@link CLDensityProgram} evaluates graphs at arbitrary positions, this one evaluates
 * them at every block of a chunk, with the chunk's interpolated corner grids as an input, and
 * then runs vanilla's aquifer and ore-vein decisions on the result. One chunk is one dispatch:
 * at 16 x 16 x 704 blocks that is already enough work items to fill the device several times
 * over, so nothing is gained by merging chunks and a good deal of latency is saved by not
 * waiting for them. A pool of streams lets a few chunks be in flight at once.
 */
public final class CLFillProgram implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * Dispatches in flight at once.
     *
     * <p>Three sufficed while the fill was the pool's only user: a chunk is already 180k work
     * items. The height maps now share it, one per chunk that structure placement asks about,
     * and each is a short dispatch a worker waits for; with three streams the wait for a free
     * stream was longer than the map itself, and six measured 32.9 s against 35.7 s.
     */
    public static final int STREAMS = Math.max(1, Integer.getInteger("c2me.gpu.fillStreams", 6));

    /** Ints per chunk in the parameter buffer. */
    public static final int PARAMS = 8;

    /** Longs per chunk in the seed buffer: the ore random's halves, then the aquifer's. */
    public static final int SEEDS = 4;

    /**
     * Slots in the device-side aquifer cell table, as a power of two. Eight bytes each: the
     * default is 16 MiB, room for two million cells -- a 4,000-block square of world at full
     * height -- before entries start evicting one another.
     */
    public static final int CELL_CACHE_SLOTS = 1 << Math.max(12, Math.min(28,
            Integer.getInteger("c2me.gpu.cellCacheBits", 21)));

    /** Structure pieces and jigsaw junctions a chunk may carry before it stays on the CPU. */
    public static final int MAX_PIECES = Integer.getInteger("c2me.gpu.fillMaxPieces", 128);
    public static final int MAX_JUNCTIONS = Integer.getInteger("c2me.gpu.fillMaxJunctions", 256);

    /** Ints per chunk in the beardifier buffer: eight per piece, then three per junction. */
    public static final int BEARD_STRIDE = MAX_PIECES * 8 + MAX_JUNCTIONS * 3;

    /**
     * Chunks a fill-ahead dispatch may carry. A dispatch's time is mostly fixed cost -- the
     * launches, the two transfers, and kernels a single chunk cannot fill the device with --
     * so several chunks per dispatch cost far less than several dispatches. Every stream's
     * buffers are sized for this many.
     */
    public static final int MAX_MEMBERS = Math.max(1, Math.min(16, Integer.getInteger("c2me.gpu.fillBatch", 8)));
    /** Chunks one surface dispatch decides when surfaces are decided ahead of their step. */
    public static final int SURF_MAX_MEMBERS = Math.max(1, Math.min(32, Integer.getInteger("c2me.gpu.surfaceBatch", 16)));
    /** The params buffer serves both kinds of batch. */
    private static final int PARAM_MEMBERS = Math.max(MAX_MEMBERS, SURF_MAX_MEMBERS);

    /**
     * Everything about a dimension's chunks that the kernel needs baked in.
     *
     * @param interpGrids interpolated grids per chunk, in the order the outer graphs index them
     * @param gridSide corner columns along x and z (cells plus one)
     * @param gridHeight corner rows along y (cells plus one)
     * @param fillMinY the lowest block row the fill covers
     * @param fillHeight rows covered
     * @param roots values the fused graph function produces (1, or 4 with ore veins)
     * @param cells aquifer cells per chunk
     * @param noiseMinY the noise settings' floor, where the preliminary surface walk ends
     * @param noiseHeight the noise settings' height; the walk starts one row above it
     * @param wayBelowMinY vanilla's "no fluid" level, {@code DimensionType.WAY_BELOW_MIN_Y}
     * @param deviceCells whether the aquifer cells are computed on the device
     * @param walkColumnValues flat-cached values the surface walk reads per column
     * @param cornerColumnValues flat-cached values the corner graphs read per corner column
     * @param biomes whether the six climate graphs are compiled, so biomes can be decided
     * @param climateColumnValues flat-cached values the climate graphs read per quart column
     */
    public record Shape(int interpGrids, int gridSide, int gridHeight, int cellWidth,
                        int cellHeight, int fillMinY, int fillHeight, int roots,
                        boolean aquifers, int cells, int gridSizeX, int gridSizeZ,
                        int seaLevel, int lavaCutoff, boolean fluidIsWater, boolean veins,
                        boolean debug, int noiseMinY, int noiseHeight, int wayBelowMinY,
                        boolean deviceCells, int walkColumnValues, int cornerColumnValues,
                        boolean biomes, int climateColumnValues) {

        /** Preliminary surface samples per cell, {@code SURFACE_SAMPLING_OFFSETS_IN_CHUNKS}. */
        public static final int CELL_OFFSETS = 13;

        public int blocks() {
            return 256 * this.fillHeight;
        }

        public int gridStride() {
            return this.gridSide * this.gridSide * this.gridHeight;
        }

        String defines() {
            return "#define C2ME_FILL_INTERP " + this.interpGrids + "\n"
                    + "#define C2ME_FILL_GRID_SIDE " + this.gridSide + "\n"
                    + "#define C2ME_FILL_GRID_HEIGHT " + this.gridHeight + "\n"
                    + "#define C2ME_FILL_CELL_WIDTH " + this.cellWidth + "\n"
                    + "#define C2ME_FILL_CELL_HEIGHT " + this.cellHeight + "\n"
                    + "#define C2ME_FILL_MIN_Y (" + this.fillMinY + ")\n"
                    + "#define C2ME_FILL_HEIGHT " + this.fillHeight + "\n"
                    + "#define C2ME_FILL_ROOTS " + this.roots + "\n"
                    + "#define C2ME_FILL_AQUIFERS " + (this.aquifers ? 1 : 0) + "\n"
                    + "#define C2ME_FILL_CELLS " + Math.max(1, this.cells) + "\n"
                    + "#define C2ME_FILL_GRID_SIZE_X " + Math.max(1, this.gridSizeX) + "\n"
                    + "#define C2ME_FILL_GRID_SIZE_Z " + Math.max(1, this.gridSizeZ) + "\n"
                    + "#define C2ME_FILL_SEA_LEVEL (" + this.seaLevel + ")\n"
                    + "#define C2ME_FILL_LAVA_CUTOFF (" + this.lavaCutoff + ")\n"
                    + "#define C2ME_FILL_FLUID_IS_WATER " + (this.fluidIsWater ? 1 : 0) + "\n"
                    + "#define C2ME_FILL_VEINS " + (this.veins ? 1 : 0) + "\n"
                    + "#define C2ME_FILL_DEBUG " + (this.debug ? 1 : 0) + "\n"
                    + "#define C2ME_FILL_MAX_PIECES " + MAX_PIECES + "\n"
                    + "#define C2ME_FILL_BEARD_STRIDE " + BEARD_STRIDE + "\n"
                    + "#define C2ME_FILL_NOISE_MIN_Y (" + this.noiseMinY + ")\n"
                    + "#define C2ME_FILL_NOISE_HEIGHT " + this.noiseHeight + "\n"
                    + "#define C2ME_FILL_WAY_BELOW_MIN_Y (" + this.wayBelowMinY + ")\n"
                    + "#define C2ME_FILL_DEVICE_CELLS " + (this.deviceCells ? 1 : 0) + "\n"
                    + "#define C2ME_FILL_CELL_CACHE_MASK " + (CELL_CACHE_SLOTS - 1) + "\n"
                    + "#define C2ME_FILL_WALK_ROWS " + this.walkRows() + "\n"
                    + "#define C2ME_FILL_WALK_COLUMN_VALUES " + this.walkColumnValues + "\n"
                    + "#define C2ME_FILL_CORNER_COLUMN_VALUES " + this.cornerColumnValues + "\n"
                    + "#define C2ME_FILL_BIOMES " + (this.biomes ? 1 : 0) + "\n"
                    + "#define C2ME_FILL_CLIMATE_COLUMN_VALUES " + this.climateColumnValues + "\n"
                    + "#define C2ME_FILL_QUART_ROWS " + (this.fillHeight / 4) + "\n";
        }

        /** Quart positions per chunk: sixteen columns by the rows of the fill range. */
        public int quarts() {
            return 16 * (this.fillHeight / 4);
        }

        /** Rows the preliminary surface walk visits: one above the noise range down to its floor. */
        public int walkRows() {
            return this.noiseHeight / this.cellHeight + 1;
        }
    }

    private static final class Stream {
        final long queue;
        final long kernel;
        final long cornerKernel;
        /** The corner column prelude and its values, or 0 when the corner graphs have no flat caches. */
        long cornerPreludeKernel;
        long cornerColsBuf;
        /** The biome kernels and buffers, or 0 when the program carries no climate graphs. */
        long climatePreludeKernel;
        long biomesKernel;
        long climColsBuf;
        long biomesBuf;
        ByteBuffer biomesStage;
        /** The surface kernels and buffers, or 0 when the program carries no surface rules. */
        long surfaceCornersKernel;
        long surfaceColumnsKernel;
        long surfCornersBuf;
        long surfCodesBuf;
        long surfGridBuf;
        long surfOutBuf;
        long surfRangesBuf;
        long surfFlagsBuf;
        ByteBuffer surfCodesStage;
        ByteBuffer surfGridStage;
        ByteBuffer surfOutStage;
        ByteBuffer surfRangesStage;
        ByteBuffer surfFlagsStage;
        /** The cell kernels, or 0 when the host supplies the cells. */
        final long cellsLookupKernel;
        final long cellsPreludeKernel;
        final long cellsWalkKernel;
        final long cellsFinishKernel;
        final long levelsBuf;
        final long colvalsBuf;
        final long paramsBuf;
        final long seedsBuf;
        final long gridsBuf;
        final long cellsBuf;
        final long beardBuf;
        final long outBuf;
        final long debugBuf;
        final ByteBuffer paramsStage;
        final ByteBuffer seedsStage;
        final ByteBuffer gridsStage;
        final ByteBuffer cellsStage;
        final ByteBuffer beardStage;
        final ByteBuffer outStage;
        final ByteBuffer debugStage;
        /** Under profiling: an event slot per stage, and which are in use this dispatch. */
        final PointerBuffer[] events = PROFILE ? eventSlots() : null;
        final boolean[] eventsUsed = new boolean[STAGES];

        Stream(long queue, long kernel, long cornerKernel, long[] cellKernels,
               long levelsBuf, long colvalsBuf,
               long paramsBuf, long seedsBuf,
               long gridsBuf, long cellsBuf, long beardBuf, long outBuf, long debugBuf,
               int gridsBytes, int cellsBytes, int outBytes, int debugBytes) {
            this.queue = queue;
            this.kernel = kernel;
            this.cornerKernel = cornerKernel;
            this.cellsLookupKernel = cellKernels[0];
            this.cellsPreludeKernel = cellKernels[1];
            this.cellsWalkKernel = cellKernels[2];
            this.cellsFinishKernel = cellKernels[3];
            this.levelsBuf = levelsBuf;
            this.colvalsBuf = colvalsBuf;
            this.paramsBuf = paramsBuf;
            this.seedsBuf = seedsBuf;
            this.gridsBuf = gridsBuf;
            this.cellsBuf = cellsBuf;
            this.beardBuf = beardBuf;
            this.outBuf = outBuf;
            this.debugBuf = debugBuf;
            this.paramsStage = MemoryUtil.memAlloc(PARAMS * 4 * PARAM_MEMBERS);
            this.seedsStage = MemoryUtil.memAlloc(SEEDS * 8);
            this.gridsStage = MemoryUtil.memAlloc(gridsBytes);
            this.cellsStage = MemoryUtil.memAlloc(cellsBytes);
            this.beardStage = MemoryUtil.memAlloc(BEARD_STRIDE * 4 * MAX_MEMBERS);
            this.outStage = MemoryUtil.memAlloc(outBytes);
            this.debugStage = MemoryUtil.memAlloc(debugBytes);
        }

        void free() {
            if (this.biomesStage != null) MemoryUtil.memFree(this.biomesStage);
            if (this.surfCodesStage != null) MemoryUtil.memFree(this.surfCodesStage);
            if (this.surfGridStage != null) MemoryUtil.memFree(this.surfGridStage);
            if (this.surfOutStage != null) MemoryUtil.memFree(this.surfOutStage);
            if (this.surfRangesStage != null) MemoryUtil.memFree(this.surfRangesStage);
            if (this.surfFlagsStage != null) MemoryUtil.memFree(this.surfFlagsStage);
            MemoryUtil.memFree(this.paramsStage);
            MemoryUtil.memFree(this.seedsStage);
            MemoryUtil.memFree(this.gridsStage);
            MemoryUtil.memFree(this.cellsStage);
            MemoryUtil.memFree(this.beardStage);
            MemoryUtil.memFree(this.outStage);
            MemoryUtil.memFree(this.debugStage);
        }
    }

    /**
     * Device time per stage of a dispatch, from OpenCL event timestamps, when
     * {@code -Dc2me.gpu.profilePipeline=true}. Says which kernels the device spends its time
     * in and whether it is busy for the whole of the host's wait, which is what decides
     * whether more work per dispatch would help.
     */
    private static final boolean PROFILE = PipelineProfile.ENABLED;
    private static final int PROFILE_EVERY = Math.max(100, Integer.getInteger("c2me.gpu.profileEvery", 20000));
    private static final String[] STAGE_NAMES = {
            "upload", "cells lookup", "cells prelude", "cells walk", "cells finish",
            "corner prelude", "corners", "blocks", "climate prelude", "biomes", "readback",
            "surface upload", "surface corners", "surface columns", "surface readback"};
    private static final int ST_UPLOAD = 0, ST_LOOKUP = 1, ST_CPRELUDE = 2, ST_WALK = 3, ST_FINISH = 4,
            ST_CORNER_PRELUDE = 5, ST_CORNERS = 6, ST_BLOCKS = 7, ST_CLIMATE = 8, ST_BIOMES = 9, ST_READ = 10,
            ST_SURF_UPLOAD = 11, ST_SURF_CORNERS = 12, ST_SURF_COLUMNS = 13, ST_SURF_READ = 14;
    private static final int STAGES = STAGE_NAMES.length;
    private static final java.util.concurrent.atomic.AtomicLong[] STAGE_NANOS = new java.util.concurrent.atomic.AtomicLong[STAGES];
    static {
        for (int i = 0; i < STAGES; i++) STAGE_NANOS[i] = new java.util.concurrent.atomic.AtomicLong();
    }
    private static final java.util.concurrent.atomic.AtomicLong profiledFills = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong profiledFillHostNanos = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong profiledSurfaces = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong profiledSurfaceHostNanos = new java.util.concurrent.atomic.AtomicLong();
    private static final long PROFILE_BEGAN = System.nanoTime();

    /** One event slot per stage; the commands of a dispatch write their events here. */
    private static PointerBuffer[] eventSlots() {
        PointerBuffer[] slots = new PointerBuffer[STAGES];
        for (int i = 0; i < STAGES; i++) slots[i] = MemoryUtil.memAllocPointer(1);
        return slots;
    }

    /** After a blocking read: reads every recorded event's duration into its stage, releases it. */
    private static void harvest(PointerBuffer[] slots, boolean[] used) {
        for (int i = 0; i < STAGES; i++) {
            if (!used[i]) continue;
            long event = slots[i].get(0);
            if (event != 0L) {
                try {
                    STAGE_NANOS[i].addAndGet(CLContext.eventDuration(event));
                } catch (Throwable ignored) {
                }
                CL10.clReleaseEvent(event);
                slots[i].put(0, 0L);
            }
            used[i] = false;
        }
    }

    private static PointerBuffer slot(PointerBuffer[] slots, boolean[] used, int stage) {
        if (slots == null) return null;
        used[stage] = true;
        return slots[stage];
    }

    private static void reportProfile() {
        long fills = profiledFills.get();
        long surfaces = profiledSurfaces.get();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("fill dispatch profile over %d dispatches: host %.0f us/dispatch; device:",
                fills, profiledFillHostNanos.get() / 1000.0 / Math.max(1, fills)));
        long fillDevice = 0;
        for (int i = ST_UPLOAD; i <= ST_READ; i++) {
            long ns = STAGE_NANOS[i].get();
            fillDevice += ns;
            sb.append(String.format(" %s %.0f,", STAGE_NAMES[i], ns / 1000.0 / Math.max(1, fills)));
        }
        sb.append(String.format(" total %.0f us (%.0f%% of host)", fillDevice / 1000.0 / Math.max(1, fills),
                100.0 * fillDevice / Math.max(1, profiledFillHostNanos.get())));
        long surfDevice = 0;
        if (surfaces > 0) {
            sb.append(String.format("%n   surface dispatch profile over %d: host %.0f us/dispatch; device:",
                    surfaces, profiledSurfaceHostNanos.get() / 1000.0 / surfaces));
            for (int i = ST_SURF_UPLOAD; i <= ST_SURF_READ; i++) {
                long ns = STAGE_NANOS[i].get();
                surfDevice += ns;
                sb.append(String.format(" %s %.0f,", STAGE_NAMES[i], ns / 1000.0 / surfaces));
            }
            sb.append(String.format(" total %.0f us (%.0f%% of host)", surfDevice / 1000.0 / surfaces,
                    100.0 * surfDevice / Math.max(1, profiledSurfaceHostNanos.get())));
        }
        long wall = System.nanoTime() - PROFILE_BEGAN;
        sb.append(String.format("%n   device busy %.0f%% of wall since the first dispatch (%.1f s)",
                100.0 * (fillDevice + surfDevice) / Math.max(1, wall), wall / 1e9));
        LOGGER.info("{}", sb);
    }

    private final CLContext context;
    private final Shape shape;
    private final boolean singlePrecision;
    /** The surface rules this program carries, or null. */
    private final com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.Spec surface;
    private final java.util.concurrent.atomic.AtomicLong dispatches = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong dispatchNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong waitNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong slowestNanos = new java.util.concurrent.atomic.AtomicLong();
    private final Stream[] streams;
    private final ArrayBlockingQueue<Stream> free;
    /**
     * Streams reserved for the surface step. A surface dispatch is short and a worker waits on
     * it; when it queued behind the fills for one of their streams it waited longer for the
     * stream than for the device.
     */
    private final ArrayBlockingQueue<Stream> surfaceFree;

    /** Streams reserved for the surface step, on top of the fill streams. */
    private static final int SURFACE_STREAMS = Math.max(1, Integer.getInteger("c2me.gpu.surfaceStreams", 4));

    /**
     * The share of a device's reported memory this is willing to hold in stream buffers.
     *
     * <p>Not all of it, and not close. The driver has to fit the compiled program, its own
     * working set and whatever else is using the card; a fused block-fill kernel is over a
     * million characters of OpenCL C and its compiled form is not small. The number exists
     * because the buffers are sized per stream and the stream count was previously fixed at the
     * development card's 20 GiB -- fine there, and on a 4 GiB card an allocation failure during
     * start-up rather than a slower generator.
     */
    private static final double GPU_MEMORY_SHARE = Math.max(0.05, Math.min(0.9,
            Double.parseDouble(System.getProperty("c2me.gpu.memoryShare", "0.35"))));

    private CLFillProgram(CLContext context, Shape shape, boolean singlePrecision,
                          Stream[] streams, com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.Spec surface) {
        this.context = context;
        this.shape = shape;
        this.singlePrecision = singlePrecision;
        this.surface = surface;
        this.streams = streams;
        // On a small card the stream count is cut to fit its memory, and the reserved surface
        // streams can then be most or all of what is left. Keep at least one of each: a queue
        // of zero throws, and a surface path with no stream would deadlock the step that waits
        // on it.
        int fillStreams = surface != null
                ? Math.max(1, streams.length - Math.min(SURFACE_STREAMS, streams.length - 1))
                : streams.length;
        this.free = new ArrayBlockingQueue<>(fillStreams);
        for (int i = 0; i < fillStreams; i++) this.free.add(streams[i]);
        this.surfaceFree = new ArrayBlockingQueue<>(Math.max(1, streams.length - fillStreams));
        for (int i = fillStreams; i < streams.length; i++) this.surfaceFree.add(streams[i]);
    }

    public Shape shape() {
        return this.shape;
    }

    /** Dispatch count, mean time from borrow to result, mean wait for a stream, slowest. */
    public String describeStats() {
        long n = this.dispatches.get();
        if (n == 0) return "no fill dispatches";
        return String.format("%d fill dispatches, %.0f us each (%.0f us waiting for a stream), slowest %.0f us, %.1f M blocks/s",
                n, this.dispatchNanos.get() / (double) n / 1000.0,
                this.waitNanos.get() / (double) n / 1000.0,
                this.slowestNanos.get() / 1000.0,
                this.dispatchNanos.get() > 0 ? n * (double) this.shape.blocks() / (this.dispatchNanos.get() / 1e9) / 1e6 : 0.0);
    }

    /**
     * Compiles the fill program for one dimension.
     *
     * @param roots the graphs every block needs: final density, then the vein toggle when
     *              ore veins are on; interpolated markers already replaced by
     *              {@link com.ishland.c2me.opts.accel.gpu.gen.InterpolatedGridNode}s
     * @param lazy graphs only some blocks need, by the function name the kernel calls: the
     *             aquifer barrier, and the two remaining vein functions
     * @return null if any graph has no emitter or the build fails; the log says which
     */
    public static CLFillProgram compile(CLDevices.DeviceInfo device, List<AstNode> roots,
                                        java.util.Map<String, AstNode> lazy,
                                        List<AstNode> cornerRoots, List<AstNode> walkColumnRoots,
                                        List<AstNode> cornerColumnRoots,
                                        List<AstNode> climateRoots, List<AstNode> climateColumnRoots,
                                        Shape shape, float[] beardKernel,
                                        com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules.Spec surface) {
        List<AstNode> all = new ArrayList<>(roots);
        all.addAll(lazy.values());
        all.addAll(cornerRoots);
        all.addAll(walkColumnRoots);
        all.addAll(cornerColumnRoots);
        all.addAll(climateRoots);
        all.addAll(climateColumnRoots);
        if (surface != null) all.addAll(surface.noiseRoots());
        if (surface != null && !shape.deviceCells()) {
            throw new IllegalArgumentException("the surface needs the initial density the cell kernels emit");
        }
        if (shape.biomes() != (climateRoots.size() == 6)
                || climateColumnRoots.size() != shape.climateColumnValues()) {
            throw new IllegalArgumentException("climate roots do not match the shape");
        }
        if (cornerColumnRoots.size() != shape.cornerColumnValues()) {
            throw new IllegalArgumentException(cornerColumnRoots.size() + " corner column roots for a shape of " + shape.cornerColumnValues());
        }
        if (walkColumnRoots.size() != shape.walkColumnValues()) {
            throw new IllegalArgumentException(walkColumnRoots.size() + " column roots for a shape of " + shape.walkColumnValues());
        }
        for (AstNode graph : all) {
            Set<String> unsupported = CLKernelGen.unsupportedTypes(graph);
            if (!unsupported.isEmpty()) {
                LOGGER.info("Block fill stays on CPU; no OpenCL emitter for: {}", unsupported);
                return null;
            }
        }
        if (roots.size() != shape.roots()) {
            throw new IllegalArgumentException(roots.size() + " roots for a shape of " + shape.roots());
        }
        CLContext context = null;
        try {
            CLGenContext gen = new CLGenContext();
            gen.setExtraParameters(", const C2ME_REAL* c2me_interp", ", c2me_interp");
            gen.planOutlining(all);
            gen.emitRootsFused(roots, "c2me_fill_graphs", node -> CLKernelGen.emit(node, gen));
            for (java.util.Map.Entry<String, AstNode> entry : lazy.entrySet()) {
                gen.emitRootsFused(List.of(entry.getValue()), entry.getKey(),
                        node -> CLKernelGen.emit(node, gen));
            }
            gen.emitRootsFused(cornerRoots, "c2me_fill_corner_graphs",
                    node -> CLKernelGen.emit(node, gen));
            if (!walkColumnRoots.isEmpty()) {
                gen.emitRootsFused(walkColumnRoots, "c2me_fill_initial_density_column",
                        node -> CLKernelGen.emit(node, gen));
            }
            if (!cornerColumnRoots.isEmpty()) {
                gen.emitRootsFused(cornerColumnRoots, "c2me_fill_corner_column",
                        node -> CLKernelGen.emit(node, gen));
            }
            if (shape.biomes()) {
                gen.emitRootsFused(climateRoots, "c2me_fill_climate",
                        node -> CLKernelGen.emit(node, gen));
                if (!climateColumnRoots.isEmpty()) {
                    gen.emitRootsFused(climateColumnRoots, "c2me_fill_climate_column",
                            node -> CLKernelGen.emit(node, gen));
                }
            }
            if (surface != null) {
                // Each of the tree's noises is its own function: the walk samples one only
                // when a condition asks for it, so nothing is paid for a noise a column's
                // rules never reach.
                for (int k = 0; k < surface.noises(); k++) {
                    gen.emitRootsFused(List.of(surface.noiseRoots().get(k)), "c2me_surface_noise_" + k,
                            node -> CLKernelGen.emit(node, gen));
                }
            }
            String generated = gen.assembleFused(roots.size());
            String options = GpuPrecision.buildOptions();
            boolean single = options.contains("-DC2ME_REAL=float");
            String source = shape.defines()
                    + CLContext.loadSource("/c2me/gpu/noise.cl")
                    + System.lineSeparator() + generated
                    + System.lineSeparator() + CLContext.loadSource("/c2me/gpu/fill.cl");
            if (surface != null) {
                source += System.lineSeparator() + surface.defines()
                        + CLContext.loadSource("/c2me/gpu/surface.cl")
                        + System.lineSeparator() + surface.generated();
            }
            LOGGER.info("Generated OpenCL for block fill: {} chars, {} functions from {} distinct sub-graphs",
                    generated.length(), gen.outlinedFunctionCount(), gen.distinctShapeCount());
            context = new CLContext(device);
            context.buildProgram(source, options);

            CLNoiseTable noise = gen.noiseTable();
            CLBlendedTable blend = gen.blendedTable();
            long noiseDesc = context.createBuffer(noise.descriptors());
            long noisePerm = context.createBuffer(noise.permutations());
            long noiseMask = context.createBuffer(noise.masks());
            long noiseVals = context.createBuffer(noise.doubles());
            long blendDesc = context.createBuffer(blend.descriptors());
            long blendPerm = context.createBuffer(blend.permutations());
            long blendMask = context.createBuffer(blend.masks());
            long blendVals = context.createBuffer(blend.doubles());
            long simplex = context.createBuffer(gen.simplexPermutations());
            // Vanilla's own beard kernel table, read straight off the class rather than
            // recomputed, so the shape of a buried structure cannot drift from the game's.
            long beardKern = context.createBuffer(beardKernel);

            int realBytes = single ? 4 : 8;
            // Sized for a batch; a single chunk uses the front of each.
            int gridsBytes = shape.interpGrids() * shape.gridStride() * realBytes * MAX_MEMBERS;
            int cellsBytes = Math.max(1, shape.cells()) * 4 * 4 * MAX_MEMBERS;
            int outBytes = shape.blocks() * MAX_MEMBERS;
            // One cell table per program, shared by every stream and both paths: a cell is a
            // pure function of its grid coordinates, so concurrent writers agree.
            long cellCacheBuf = shape.deviceCells()
                    ? context.createZeroedDeviceBuffer((long) CELL_CACHE_SLOTS * 8L)
                    : 0L;
            // Fit the streams to the card rather than to the one this was developed on.
            //
            // Every stream carries its own copy of the per-batch buffers, so the footprint is
            // linear in the stream count and this is the only dial that can be turned after the
            // kernel is built. The tables above are shared and counted once. A device is asked
            // for at most GPU_MEMORY_SHARE of what it reports, because the driver needs room for
            // the compiled program and its own working set -- on an 8 GiB card that had just
            // reported NV_ERR_NO_MEMORY while compiling, taking the whole of it is how you turn
            // a slow start into a dead server.
            long perStream = (long) gridsBytes + cellsBytes + outBytes
                    + (long) PARAMS * 4 * PARAM_MEMBERS + (long) SEEDS * 8
                    + (shape.debug() ? (long) shape.blocks() * 8 * 4 * MAX_MEMBERS : 8);
            long shared = shape.deviceCells() ? (long) CELL_CACHE_SLOTS * 8L : 0L;
            int wanted = STREAMS + (surface != null ? SURFACE_STREAMS : 0);
            int streamCount = wanted;
            if (device.globalMemBytes() > 0) {
                long budget = (long) (device.globalMemBytes() * GPU_MEMORY_SHARE) - shared;
                int affordable = (int) Math.max(1, budget / Math.max(1, perStream));
                streamCount = Math.min(wanted, affordable);
            }
            if (streamCount != wanted) {
                LOGGER.info("Sized the GPU to this device: {} streams instead of {} "
                                + "({} MiB per stream, {} MiB of device memory)",
                        streamCount, wanted, perStream / (1024 * 1024),
                        device.globalMemBytes() / (1024 * 1024));
            }
            Stream[] streams = new Stream[streamCount];
            for (int i = 0; i < streamCount; i++) {
                long kernel = context.createKernel("c2me_fill_blocks");
                long cornerKernel = context.createKernel("c2me_fill_corners");
                long paramsBuf = context.createInputBuffer(PARAMS * 4 * PARAM_MEMBERS);
                long seedsBuf = context.createInputBuffer(SEEDS * 8);
                // Written by the corner kernel and read by the fill kernel; the host never
                // touches it, so it is device-local rather than an upload target.
                long gridsBuf = context.createOutputBuffer((gridsBytes + 7) / 8);
                // Uploaded by the host, or written by the cell kernels and read back only
                // under verification.
                long cellsBuf = shape.deviceCells()
                        ? context.createDeviceBuffer(cellsBytes)
                        : context.createInputBuffer(cellsBytes);
                long beardBuf = context.createInputBuffer(BEARD_STRIDE * 4 * MAX_MEMBERS);
                long outBuf = context.createOutputBuffer((outBytes + 7) / 8);
                // Written per member by the blocks kernel whenever the debug build is on, so a batch
                // needs room for every member even though only member 0 is ever read back.
                int debugBytes = shape.debug() ? shape.blocks() * 8 * 4 * MAX_MEMBERS : 8;
                long debugBuf = context.createOutputBuffer(debugBytes / 8);
                int a = 1;
                CL10.clSetKernelArg1p(kernel, a++, paramsBuf);
                CL10.clSetKernelArg1p(kernel, a++, seedsBuf);
                CL10.clSetKernelArg1p(kernel, a++, gridsBuf);
                CL10.clSetKernelArg1p(kernel, a++, cellsBuf);
                CL10.clSetKernelArg1p(kernel, a++, noiseDesc);
                CL10.clSetKernelArg1p(kernel, a++, noisePerm);
                CL10.clSetKernelArg1p(kernel, a++, noiseMask);
                CL10.clSetKernelArg1p(kernel, a++, noiseVals);
                CL10.clSetKernelArg1p(kernel, a++, blendDesc);
                CL10.clSetKernelArg1p(kernel, a++, blendPerm);
                CL10.clSetKernelArg1p(kernel, a++, blendMask);
                CL10.clSetKernelArg1p(kernel, a++, blendVals);
                CL10.clSetKernelArg1p(kernel, a++, simplex);
                CL10.clSetKernelArg1p(kernel, a++, beardBuf);
                CL10.clSetKernelArg1p(kernel, a++, beardKern);
                CL10.clSetKernelArg1p(kernel, a++, outBuf);
                CL10.clSetKernelArg1p(kernel, a, debugBuf);
                CL10.clSetKernelArg1i(kernel, 0, 1);
                int c = 1;
                CL10.clSetKernelArg1p(cornerKernel, c++, paramsBuf);
                CL10.clSetKernelArg1p(cornerKernel, c++, noiseDesc);
                CL10.clSetKernelArg1p(cornerKernel, c++, noisePerm);
                CL10.clSetKernelArg1p(cornerKernel, c++, noiseMask);
                CL10.clSetKernelArg1p(cornerKernel, c++, noiseVals);
                CL10.clSetKernelArg1p(cornerKernel, c++, blendDesc);
                CL10.clSetKernelArg1p(cornerKernel, c++, blendPerm);
                CL10.clSetKernelArg1p(cornerKernel, c++, blendMask);
                CL10.clSetKernelArg1p(cornerKernel, c++, blendVals);
                CL10.clSetKernelArg1p(cornerKernel, c++, simplex);
                CL10.clSetKernelArg1p(cornerKernel, c++, gridsBuf);
                int cornerColumns = shape.gridSide() * shape.gridSide();
                long cornerColsBuf = context.createDeviceBuffer(
                        cornerColumns * Math.max(1, shape.cornerColumnValues()) * realBytes * MAX_MEMBERS);
                CL10.clSetKernelArg1p(cornerKernel, c, cornerColsBuf);
                CL10.clSetKernelArg1i(cornerKernel, 0, 1);
                long cornerPreludeKernel = 0L;
                if (shape.cornerColumnValues() > 0) {
                    cornerPreludeKernel = context.createKernel("c2me_fill_corner_prelude");
                    int q = 1;
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, paramsBuf);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, noiseDesc);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, noisePerm);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, noiseMask);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, noiseVals);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, blendDesc);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, blendPerm);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, blendMask);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, blendVals);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q++, simplex);
                    CL10.clSetKernelArg1p(cornerPreludeKernel, q, cornerColsBuf);
                    CL10.clSetKernelArg1i(cornerPreludeKernel, 0, 1);
                }
                long[] cellKernels = {0L, 0L, 0L, 0L};
                long levelsBuf = 0L;
                long colvalsBuf = 0L;
                if (shape.deviceCells()) {
                    int cellsPer = Math.max(1, shape.cells());
                    levelsBuf = context.createDeviceBuffer(cellsPer * Shape.CELL_OFFSETS * 4 * MAX_MEMBERS);
                    colvalsBuf = context.createDeviceBuffer(
                            cellsPer * Shape.CELL_OFFSETS * Math.max(1, shape.walkColumnValues()) * realBytes * MAX_MEMBERS);
                    long[] tables = {noiseDesc, noisePerm, noiseMask, noiseVals, blendDesc, blendPerm, blendMask, blendVals, simplex};
                    cellKernels = bindCellKernels(context, shape, tables, paramsBuf, seedsBuf,
                            cellCacheBuf, cellsBuf, levelsBuf, colvalsBuf);
                }
                Stream stream = new Stream(context.createQueue(), kernel, cornerKernel,
                        cellKernels, levelsBuf, colvalsBuf, paramsBuf,
                        seedsBuf, gridsBuf, cellsBuf, beardBuf, outBuf, debugBuf, gridsBytes,
                        cellsBytes, outBytes, debugBytes);
                stream.cornerPreludeKernel = cornerPreludeKernel;
                stream.cornerColsBuf = cornerColsBuf;
                if (shape.biomes()) {
                    long[] tables = {noiseDesc, noisePerm, noiseMask, noiseVals, blendDesc, blendPerm, blendMask, blendVals, simplex};
                    stream.climColsBuf = context.createDeviceBuffer(16 * Math.max(1, shape.climateColumnValues()) * realBytes * MAX_MEMBERS);
                    stream.biomesBuf = context.createDeviceBuffer(shape.quarts() * 4 * MAX_MEMBERS);
                    stream.biomesStage = MemoryUtil.memAlloc(shape.quarts() * 4 * MAX_MEMBERS);
                    if (shape.climateColumnValues() > 0) {
                        long ck = context.createKernel("c2me_fill_climate_prelude");
                        int ca = 1;
                        CL10.clSetKernelArg1p(ck, ca++, paramsBuf);
                        for (long table : tables) CL10.clSetKernelArg1p(ck, ca++, table);
                        CL10.clSetKernelArg1p(ck, ca, stream.climColsBuf);
                        CL10.clSetKernelArg1i(ck, 0, 1);
                        stream.climatePreludeKernel = ck;
                    }
                    long bk = context.createKernel("c2me_fill_biomes");
                    int bb = 1;
                    CL10.clSetKernelArg1p(bk, bb++, paramsBuf);
                    for (long table : tables) CL10.clSetKernelArg1p(bk, bb++, table);
                    CL10.clSetKernelArg1p(bk, bb++, stream.climColsBuf);
                    // The biome table and its size are bound when the host has them.
                    bb += 2;
                    CL10.clSetKernelArg1p(bk, bb, stream.biomesBuf);
                    CL10.clSetKernelArg1i(bk, 0, 1);
                    stream.biomesKernel = bk;
                }
                if (surface != null) {
                    long[] tables = {noiseDesc, noisePerm, noiseMask, noiseVals, blendDesc, blendPerm, blendMask, blendVals, simplex};
                    int height = surface.height();
                    int codesBytes = 256 * height;
                    int gridBytes = 36 * surface.rows() * 4;
                    // Sized for a batch of surfaces decided ahead; a step's own dispatch is one member.
                    int sm = SURF_MAX_MEMBERS;
                    stream.surfCornersBuf = context.createDeviceBuffer(4 * 4 * sm);
                    stream.surfCodesBuf = context.createInputBuffer(codesBytes * sm);
                    stream.surfGridBuf = context.createInputBuffer(gridBytes * sm);
                    stream.surfOutBuf = context.createOutputBuffer((codesBytes * sm + 7) / 8);
                    stream.surfRangesBuf = context.createOutputBuffer(512 * 4 * sm / 8);
                    stream.surfFlagsBuf = context.createOutputBuffer(1);
                    stream.surfCodesStage = MemoryUtil.memAlloc(codesBytes * sm);
                    stream.surfGridStage = MemoryUtil.memAlloc(gridBytes * sm);
                    stream.surfOutStage = MemoryUtil.memAlloc(codesBytes * sm);
                    stream.surfRangesStage = MemoryUtil.memAlloc(512 * 4 * sm);
                    stream.surfFlagsStage = MemoryUtil.memAlloc(8);
                    long ck = context.createKernel("c2me_surface_corners");
                    int sa = 1;
                    CL10.clSetKernelArg1p(ck, sa++, paramsBuf);
                    for (long table : tables) CL10.clSetKernelArg1p(ck, sa++, table);
                    CL10.clSetKernelArg1p(ck, sa, stream.surfCornersBuf);
                    CL10.clSetKernelArg1i(ck, 0, 1);
                    stream.surfaceCornersKernel = ck;
                    long sk = context.createKernel("c2me_surface_columns");
                    // Slots: 0 members, 1 params, 2 seeds, 3..11 tables, 12 codes, 13 grid,
                    // 14 corners, 15..21 the per-dimension tables and the biome count, 22 out,
                    // 23 ranges, 24 flags. The seeds and the per-dimension tables are bound by
                    // setSurfaceTables.
                    CL10.clSetKernelArg1p(sk, 1, paramsBuf);
                    int sb = 3;
                    for (long table : tables) CL10.clSetKernelArg1p(sk, sb++, table);
                    CL10.clSetKernelArg1p(sk, 12, stream.surfCodesBuf);
                    CL10.clSetKernelArg1p(sk, 13, stream.surfGridBuf);
                    CL10.clSetKernelArg1p(sk, 14, stream.surfCornersBuf);
                    CL10.clSetKernelArg1p(sk, 22, stream.surfOutBuf);
                    CL10.clSetKernelArg1p(sk, 23, stream.surfRangesBuf);
                    CL10.clSetKernelArg1p(sk, 24, stream.surfFlagsBuf);
                    CL10.clSetKernelArg1i(sk, 0, 1);
                    stream.surfaceColumnsKernel = sk;
                }
                streams[i] = stream;
            }
            LOGGER.info("Compiled the block fill for GPU: {} graphs over {} interpolated grids, "
                            + "{} blocks per chunk, {} streams, {} precision, aquifer cells {}",
                    roots.size(), shape.interpGrids(), shape.blocks(), STREAMS,
                    single ? "single" : "double",
                    shape.deviceCells() ? "on the device" : "from the host");
            return new CLFillProgram(context, shape, single, streams, surface);
        } catch (Throwable t) {
            LOGGER.warn("Failed to compile the block fill for GPU; staying on CPU", t);
            if (context != null) {
                try {
                    context.close();
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    /**
     * Creates the cell kernels over one set of buffers and binds their arguments.
     *
     * @return lookup, prelude (0 when the walk graph has no flat caches), walk, finish
     */
    private static long[] bindCellKernels(CLContext context, Shape shape, long[] tables,
                                          long paramsBuf, long seedsBuf, long cacheBuf,
                                          long cellsBuf, long levelsBuf, long colvalsBuf) {
        long lookup = context.createKernel("c2me_fill_cells_lookup");
        long walk = context.createKernel("c2me_fill_cells_walk");
        long finish = context.createKernel("c2me_fill_cells_finish");
        long prelude = 0L;
        if (shape.walkColumnValues() > 0) {
            prelude = context.createKernel("c2me_fill_cells_prelude");
            int p = 1;
            CL10.clSetKernelArg1p(prelude, p++, paramsBuf);
            CL10.clSetKernelArg1p(prelude, p++, seedsBuf);
            for (long table : tables) CL10.clSetKernelArg1p(prelude, p++, table);
            CL10.clSetKernelArg1p(prelude, p++, cellsBuf);
            CL10.clSetKernelArg1p(prelude, p, colvalsBuf);
            CL10.clSetKernelArg1i(prelude, 0, 1);
        }
        int a = 1;
        CL10.clSetKernelArg1p(lookup, a++, paramsBuf);
        CL10.clSetKernelArg1p(lookup, a++, seedsBuf);
        CL10.clSetKernelArg1p(lookup, a++, cacheBuf);
        CL10.clSetKernelArg1p(lookup, a++, cellsBuf);
        CL10.clSetKernelArg1p(lookup, a, levelsBuf);
        CL10.clSetKernelArg1i(lookup, 0, 1);
        int b = 1;
        CL10.clSetKernelArg1p(walk, b++, paramsBuf);
        CL10.clSetKernelArg1p(walk, b++, seedsBuf);
        for (long table : tables) CL10.clSetKernelArg1p(walk, b++, table);
        CL10.clSetKernelArg1p(walk, b++, cellsBuf);
        CL10.clSetKernelArg1p(walk, b++, colvalsBuf);
        CL10.clSetKernelArg1p(walk, b, levelsBuf);
        CL10.clSetKernelArg1i(walk, 0, 1);
        int c = 1;
        CL10.clSetKernelArg1p(finish, c++, paramsBuf);
        CL10.clSetKernelArg1p(finish, c++, seedsBuf);
        for (long table : tables) CL10.clSetKernelArg1p(finish, c++, table);
        CL10.clSetKernelArg1p(finish, c++, cacheBuf);
        CL10.clSetKernelArg1p(finish, c++, cellsBuf);
        CL10.clSetKernelArg1p(finish, c, levelsBuf);
        CL10.clSetKernelArg1i(finish, 0, 1);
        return new long[]{lookup, prelude, walk, finish};
    }

    /** The corner column prelude, when the corner graphs have flat caches, then the lattice. */
    private void enqueueCorners(Stream stream, int members) {
        if (stream.cornerPreludeKernel != 0L) {
            CL10.clSetKernelArg1i(stream.cornerPreludeKernel, 0, members);
            this.context.enqueue(stream.queue, stream.cornerPreludeKernel,
                    members * this.shape.gridSide() * this.shape.gridSide(),
                    slot(stream.events, stream.eventsUsed, ST_CORNER_PRELUDE));
        }
        CL10.clSetKernelArg1i(stream.cornerKernel, 0, members);
        this.context.enqueue(stream.queue, stream.cornerKernel, members * this.shape.gridStride(),
                slot(stream.events, stream.eventsUsed, ST_CORNERS));
    }

    /** Enqueues the cell kernels for {@code members} chunks or queries. */
    private void enqueueCells(Stream stream, long lookup, long prelude, long walk, long finish, int members) {
        int cellsPer = Math.max(1, this.shape.cells());
        CL10.clSetKernelArg1i(lookup, 0, members);
        CL10.clSetKernelArg1i(walk, 0, members);
        CL10.clSetKernelArg1i(finish, 0, members);
        this.context.enqueue(stream.queue, lookup, members * cellsPer,
                slot(stream.events, stream.eventsUsed, ST_LOOKUP));
        if (prelude != 0L) {
            CL10.clSetKernelArg1i(prelude, 0, members);
            this.context.enqueue(stream.queue, prelude, members * cellsPer * Shape.CELL_OFFSETS,
                    slot(stream.events, stream.eventsUsed, ST_CPRELUDE));
        }
        this.context.enqueue(stream.queue, walk, members * cellsPer * Shape.CELL_OFFSETS,
                slot(stream.events, stream.eventsUsed, ST_WALK));
        this.context.enqueue(stream.queue, finish, members * cellsPer,
                slot(stream.events, stream.eventsUsed, ST_FINISH));
    }

    /** The biome table, once uploaded; null until then. */
    private volatile long biomeTableBuf;
    private volatile int biomeEntries;

    /**
     * Uploads the dimension's biome table and binds it to the biome kernels.
     *
     * @param entries {@link com.ishland.c2me.opts.accel.gpu.common.GpuBiomes#ENTRY} longs per
     *                biome: the six parameter ranges and the offset
     */
    public synchronized void setBiomeTable(long[] entries, int count) {
        if (!this.shape.biomes()) throw new IllegalStateException("this program carries no climate graphs");
        if (this.biomeTableBuf != 0L) return;
        double[] asDoubles = null;
        // createBuffer has no long[] flavour; longs travel as the bytes they are.
        ByteBuffer staging = MemoryUtil.memAlloc(Math.max(8, entries.length * 8));
        try {
            staging.asLongBuffer().put(entries);
            staging.limit(Math.max(8, entries.length * 8));
            this.biomeTableBuf = this.context.createBufferFromBytes(staging);
        } finally {
            MemoryUtil.memFree(staging);
        }
        this.biomeEntries = count;
        for (Stream stream : this.streams) {
            // Argument slots: 0 members, 1 params, 2..10 tables, 11 climate columns, 12 table,
            // 13 entries, 14 biomes.
            CL10.clSetKernelArg1p(stream.biomesKernel, 12, this.biomeTableBuf);
            CL10.clSetKernelArg1i(stream.biomesKernel, 13, count);
        }
    }

    public boolean hasBiomeTable() {
        return this.biomeTableBuf != 0L;
    }

    /** Whether this program carries the dimension's surface rules. */
    public boolean hasSurface() {
        return this.surface != null;
    }

    private volatile boolean surfaceTablesBound;

    /**
     * Uploads the per-dimension tables the surface walk reads and binds them to every stream.
     *
     * @param seeds slot 0 the biome zoom seed, then lo, hi per positional random
     * @param sets one byte per (biome set, biome): membership
     * @param temps each biome's base temperature
     * @param mods 1 for a biome with the frozen temperature modifier
     * @param simplex2d the permutation tables of the temperature noises' octaves, 512 ints each
     * @param simplexDesc four doubles per temperature noise: first octave, count, input factor,
     *                    value factor
     * @param bands the 192 clay bands as palette codes
     * @param biomeCount the biome list's length, the stride of {@code sets}
     */
    public synchronized void setSurfaceTables(long[] seeds, byte[] sets, float[] temps, byte[] mods,
                                              int[] simplex2d, double[] simplexDesc, byte[] bands,
                                              int biomeCount) {
        if (this.surface == null) throw new IllegalStateException("this program carries no surface rules");
        if (this.surfaceTablesBound) return;
        long seedsBuf;
        ByteBuffer staging = MemoryUtil.memAlloc(Math.max(8, seeds.length * 8));
        try {
            staging.asLongBuffer().put(seeds);
            staging.limit(Math.max(8, seeds.length * 8));
            seedsBuf = this.context.createBufferFromBytes(staging);
        } finally {
            MemoryUtil.memFree(staging);
        }
        long setsBuf = this.context.createBuffer(sets.length == 0 ? new byte[1] : sets);
        long tempsBuf = this.context.createBuffer(temps.length == 0 ? new float[1] : temps);
        long modsBuf = this.context.createBuffer(mods.length == 0 ? new byte[1] : mods);
        long simplexBuf = this.context.createBuffer(simplex2d.length == 0 ? new int[1] : simplex2d);
        long descBuf = this.context.createBuffer(simplexDesc.length == 0 ? new double[1] : simplexDesc);
        long bandsBuf = this.context.createBuffer(bands);
        for (Stream stream : this.streams) {
            long sk = stream.surfaceColumnsKernel;
            CL10.clSetKernelArg1p(sk, 2, seedsBuf);
            CL10.clSetKernelArg1p(sk, 15, setsBuf);
            CL10.clSetKernelArg1p(sk, 16, tempsBuf);
            CL10.clSetKernelArg1p(sk, 17, modsBuf);
            CL10.clSetKernelArg1p(sk, 18, simplexBuf);
            CL10.clSetKernelArg1p(sk, 19, descBuf);
            CL10.clSetKernelArg1p(sk, 20, bandsBuf);
            CL10.clSetKernelArg1i(sk, 21, biomeCount);
        }
        this.surfaceTablesBound = true;
    }

    /**
     * Builds one chunk's surface: the four corner levels, then every column through the rules.
     *
     * @param params {@link #PARAMS} ints, of which the block x and z are read
     * @param codes one class per block, column-major x, z, y over the chunk's height
     * @param grid the stored biomes of the six-by-six quart columns around the chunk
     * @param out receives one palette code per block, or 0xFF where the block is unchanged
     * @param ranges receives two ints per column: the lowest and highest changed row
     * @return the chunk's flags: nonzero when a column lies in a biome whose extension the
     *         kernel does not carry, in which case nothing in {@code out} is to be used
     */
    public int evaluateSurface(int[] params, byte[] codes, int[] grid, byte[] out, int[] ranges) {
        return evaluateSurfaceBatch(1, params, codes, grid, out, ranges);
    }

    /**
     * Builds the surfaces of {@code members} chunks in one dispatch: one upload of every
     * chunk's classes and biome grid, one launch of each kernel, one readback.
     *
     * @param members chunks in the batch, at most {@link #SURF_MAX_MEMBERS}
     * @param params {@link #PARAMS} ints per member, of which the block x and z are read
     * @param codes one class per block per member, column-major x, z, y
     * @param grid the six-by-six quart columns per member
     * @param out one palette code per block per member, or 0xFF where the block is unchanged
     * @param ranges two ints per column per member: the lowest and highest changed row
     * @return the flags word, zero for every chunk the kernel carries whole
     */
    public int evaluateSurfaceBatch(int members, int[] params, byte[] codes, int[] grid, byte[] out, int[] ranges) {
        if (this.surface == null || !this.surfaceTablesBound) {
            throw new IllegalStateException("this program cannot build surfaces");
        }
        if (members < 1 || members > SURF_MAX_MEMBERS) throw new IllegalArgumentException("members " + members);
        int codesBytes = 256 * this.surface.height();
        int gridInts = 36 * this.surface.rows();
        if (params.length < PARAMS * members || codes.length < codesBytes * members
                || out.length < codesBytes * members || ranges.length < 512 * members
                || grid.length < gridInts * members) {
            throw new IllegalArgumentException("surface buffers do not match the program");
        }
        final Stream stream;
        try {
            stream = this.surfaceFree.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a GPU stream", e);
        }
        long surfaceBegan = System.nanoTime();
        try {
            stream.paramsStage.clear();
            stream.paramsStage.asIntBuffer().put(params, 0, PARAMS * members);
            stream.paramsStage.limit(PARAMS * 4 * members);
            this.context.writeAsync(stream.queue, stream.paramsBuf, stream.paramsStage);
            stream.surfCodesStage.clear();
            stream.surfCodesStage.put(codes, 0, codesBytes * members).flip();
            this.context.writeAsync(stream.queue, stream.surfCodesBuf, stream.surfCodesStage,
                    slot(stream.events, stream.eventsUsed, ST_SURF_UPLOAD));
            stream.surfGridStage.clear();
            stream.surfGridStage.asIntBuffer().put(grid, 0, gridInts * members);
            stream.surfGridStage.limit(gridInts * 4 * members);
            this.context.writeAsync(stream.queue, stream.surfGridBuf, stream.surfGridStage);
            this.context.fillInts(stream.queue, stream.surfFlagsBuf, 0, 1);
            CL10.clSetKernelArg1i(stream.surfaceCornersKernel, 0, members);
            this.context.enqueue(stream.queue, stream.surfaceCornersKernel, 4 * members,
                    slot(stream.events, stream.eventsUsed, ST_SURF_CORNERS));
            CL10.clSetKernelArg1i(stream.surfaceColumnsKernel, 0, members);
            this.context.enqueue(stream.queue, stream.surfaceColumnsKernel, 256 * members,
                    slot(stream.events, stream.eventsUsed, ST_SURF_COLUMNS));
            stream.surfOutStage.clear().limit(codesBytes * members);
            this.context.readInto(stream.queue, stream.surfOutBuf, stream.surfOutStage,
                    slot(stream.events, stream.eventsUsed, ST_SURF_READ));
            stream.surfRangesStage.clear().limit(512 * 4 * members);
            this.context.readInto(stream.queue, stream.surfRangesBuf, stream.surfRangesStage);
            stream.surfFlagsStage.clear().limit(4);
            this.context.readInto(stream.queue, stream.surfFlagsBuf, stream.surfFlagsStage);
            stream.surfOutStage.get(out, 0, codesBytes * members);
            stream.surfRangesStage.asIntBuffer().get(ranges, 0, 512 * members);
            if (PROFILE) {
                harvest(stream.events, stream.eventsUsed);
                profiledSurfaceHostNanos.addAndGet(System.nanoTime() - surfaceBegan);
                profiledSurfaces.incrementAndGet();
            }
            return stream.surfFlagsStage.asIntBuffer().get(0);
        } finally {
            this.surfaceFree.add(stream);
        }
    }

    /** The biome kernels for {@code members} chunks whose params are uploaded; then read them back. */
    private void enqueueBiomes(Stream stream, int members) {
        if (stream.climatePreludeKernel != 0L) {
            CL10.clSetKernelArg1i(stream.climatePreludeKernel, 0, members);
            this.context.enqueue(stream.queue, stream.climatePreludeKernel, members * 16,
                    slot(stream.events, stream.eventsUsed, ST_CLIMATE));
        }
        CL10.clSetKernelArg1i(stream.biomesKernel, 0, members);
        this.context.enqueue(stream.queue, stream.biomesKernel, members * this.shape.quarts(),
                slot(stream.events, stream.eventsUsed, ST_BIOMES));
    }

    /**
     * Decides one chunk's biomes alone: the climate kernels over the chunk's parameters.
     *
     * @param biomesOut receives one table index per quart, indexed (row * 16 + x * 4 + z)
     */
    public void evaluateBiomes(int[] params, int[] biomesOut) {
        if (!this.shape.biomes() || this.biomeTableBuf == 0L) {
            throw new IllegalStateException("this program cannot decide biomes");
        }
        if (biomesOut.length != this.shape.quarts()) {
            throw new IllegalArgumentException("biomes " + biomesOut.length);
        }
        final Stream stream;
        try {
            stream = this.free.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a GPU stream", e);
        }
        try {
            stream.paramsStage.clear();
            stream.paramsStage.asIntBuffer().put(params, 0, PARAMS);
            stream.paramsStage.limit(PARAMS * 4);
            this.context.writeAsync(stream.queue, stream.paramsBuf, stream.paramsStage);
            enqueueBiomes(stream, 1);
            stream.biomesStage.clear().limit(biomesOut.length * 4);
            this.context.readInto(stream.queue, stream.biomesBuf, stream.biomesStage);
            stream.biomesStage.asIntBuffer().get(biomesOut, 0, biomesOut.length);
        } finally {
            this.free.add(stream);
        }
    }

    /**
     * Fills one chunk.
     *
     * @param params {@link #PARAMS} ints: block x, block z, aquifer grid minimum x, y, z
     * @param seeds {@link #SEEDS} longs: the ore random's seed halves, then the aquifer's
     * @param cells four ints per aquifer cell; null when there are no aquifers, or when the
     *              program computes the cells itself
     * @param out one byte per block, column-major x, z, y
     * @param cellsOut if not null, receives the cells the device computed
     * @param biomesOut if not null, and the program carries the biome table, receives the
     *                  chunk's biomes as table indices, one per quart
     */
    public void evaluate(int[] params, long[] seeds, int[] cells, int[] beard,
                         byte[] out, float[] debugOut, int[] cellsOut, int[] biomesOut) {
        if (out.length != this.shape.blocks()) {
            throw new IllegalArgumentException("out " + out.length + " != " + this.shape.blocks());
        }
        final Stream stream;
        long began = System.nanoTime();
        try {
            stream = this.free.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a GPU stream", e);
        }
        long borrowed = System.nanoTime();
        this.waitNanos.addAndGet(borrowed - began);
        try {
            stream.paramsStage.clear();
            stream.paramsStage.asIntBuffer().put(params, 0, PARAMS);
            stream.paramsStage.limit(PARAMS * 4);
            stream.seedsStage.clear();
            stream.seedsStage.asLongBuffer().put(seeds, 0, SEEDS);
            stream.seedsStage.limit(SEEDS * 8);
            this.context.writeAsync(stream.queue, stream.paramsBuf, stream.paramsStage,
                    slot(stream.events, stream.eventsUsed, ST_UPLOAD));
            this.context.writeAsync(stream.queue, stream.seedsBuf, stream.seedsStage);
            if (cells != null && cells.length > 0) {
                stream.cellsStage.clear();
                stream.cellsStage.asIntBuffer().put(cells, 0, cells.length);
                stream.cellsStage.limit(cells.length * 4);
                this.context.writeAsync(stream.queue, stream.cellsBuf, stream.cellsStage);
            }
            if (beard != null && beard.length > 0) {
                stream.beardStage.clear();
                stream.beardStage.asIntBuffer().put(beard, 0, beard.length);
                stream.beardStage.limit(beard.length * 4);
                this.context.writeAsync(stream.queue, stream.beardBuf, stream.beardStage);
            }
            // In-order queue, so each kernel sees the previous one's output without the host
            // synchronising: cells, then corners, then the fill.
            if (cells == null && stream.cellsLookupKernel != 0L) {
                enqueueCells(stream, stream.cellsLookupKernel, stream.cellsPreludeKernel,
                        stream.cellsWalkKernel, stream.cellsFinishKernel, 1);
            }
            enqueueCorners(stream, 1);
            CL10.clSetKernelArg1i(stream.kernel, 0, 1);
            this.context.enqueue(stream.queue, stream.kernel, this.shape.blocks(),
                    slot(stream.events, stream.eventsUsed, ST_BLOCKS));
            stream.outStage.clear().limit(out.length);
            this.context.readInto(stream.queue, stream.outBuf, stream.outStage,
                    slot(stream.events, stream.eventsUsed, ST_READ));
            stream.outStage.get(out, 0, out.length);
            if (cellsOut != null && stream.cellsLookupKernel != 0L) {
                stream.cellsStage.clear().limit(cellsOut.length * 4);
                this.context.readInto(stream.queue, stream.cellsBuf, stream.cellsStage);
                stream.cellsStage.asIntBuffer().get(cellsOut, 0, cellsOut.length);
            }
            if (biomesOut != null && stream.biomesKernel != 0L && this.biomeTableBuf != 0L) {
                enqueueBiomes(stream, 1);
                stream.biomesStage.clear().limit(biomesOut.length * 4);
                this.context.readInto(stream.queue, stream.biomesBuf, stream.biomesStage);
                stream.biomesStage.asIntBuffer().get(biomesOut, 0, biomesOut.length);
            }
            if (debugOut != null && this.shape.debug()) {
                stream.debugStage.clear().limit(debugOut.length * 4);
                this.context.readInto(stream.queue, stream.debugBuf, stream.debugStage);
                stream.debugStage.asFloatBuffer().get(debugOut, 0, debugOut.length);
            }
            long took = System.nanoTime() - borrowed;
            this.dispatches.incrementAndGet();
            this.dispatchNanos.addAndGet(took);
            this.slowestNanos.accumulateAndGet(took, Math::max);
            if (PROFILE) {
                harvest(stream.events, stream.eventsUsed);
                profiledFillHostNanos.addAndGet(took);
                if (profiledFills.incrementAndGet() % PROFILE_EVERY == 0) reportProfile();
            }
        } finally {
            this.free.add(stream);
        }
    }

    /**
     * Fills several chunks in one dispatch, with the cells decided on the device and no host
     * grids: the fill-ahead's shape.
     *
     * @param members chunks in the batch, at most {@link #MAX_MEMBERS}
     * @param params {@link #PARAMS} ints per member
     * @param beards {@link #BEARD_STRIDE} ints per member, or null when no member has a beard;
     *               a member's piece and junction counts in its params say whether it reads
     * @param out {@link Shape#blocks()} bytes per member
     * @param cellsOut four ints per cell per member, or null
     * @param biomesOut one int per quart per member, or null
     */
    public void evaluateBatch(int members, int[] params, long[] seeds, int[] beards, byte[] out,
                              int[] cellsOut, int[] biomesOut) {
        if (members < 1 || members > MAX_MEMBERS) throw new IllegalArgumentException("members " + members);
        int blocks = this.shape.blocks();
        if (out.length != blocks * members || params.length < PARAMS * members) {
            throw new IllegalArgumentException("batch buffers do not match " + members + " members");
        }
        final Stream stream;
        long began = System.nanoTime();
        try {
            stream = this.free.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a GPU stream", e);
        }
        long borrowed = System.nanoTime();
        this.waitNanos.addAndGet(borrowed - began);
        try {
            if (stream.cellsLookupKernel == 0L) throw new IllegalStateException("batched fills need the cells on the device");
            stream.paramsStage.clear();
            stream.paramsStage.asIntBuffer().put(params, 0, PARAMS * members);
            stream.paramsStage.limit(PARAMS * 4 * members);
            stream.seedsStage.clear();
            stream.seedsStage.asLongBuffer().put(seeds, 0, SEEDS);
            stream.seedsStage.limit(SEEDS * 8);
            this.context.writeAsync(stream.queue, stream.paramsBuf, stream.paramsStage,
                    slot(stream.events, stream.eventsUsed, ST_UPLOAD));
            this.context.writeAsync(stream.queue, stream.seedsBuf, stream.seedsStage);
            if (beards != null) {
                stream.beardStage.clear();
                stream.beardStage.asIntBuffer().put(beards, 0, BEARD_STRIDE * members);
                stream.beardStage.limit(BEARD_STRIDE * 4 * members);
                this.context.writeAsync(stream.queue, stream.beardBuf, stream.beardStage);
            }
            enqueueCells(stream, stream.cellsLookupKernel, stream.cellsPreludeKernel,
                    stream.cellsWalkKernel, stream.cellsFinishKernel, members);
            enqueueCorners(stream, members);
            CL10.clSetKernelArg1i(stream.kernel, 0, members);
            this.context.enqueue(stream.queue, stream.kernel, blocks * members,
                    slot(stream.events, stream.eventsUsed, ST_BLOCKS));
            stream.outStage.clear().limit(out.length);
            this.context.readInto(stream.queue, stream.outBuf, stream.outStage,
                    slot(stream.events, stream.eventsUsed, ST_READ));
            stream.outStage.get(out, 0, out.length);
            if (cellsOut != null) {
                stream.cellsStage.clear().limit(cellsOut.length * 4);
                this.context.readInto(stream.queue, stream.cellsBuf, stream.cellsStage);
                stream.cellsStage.asIntBuffer().get(cellsOut, 0, cellsOut.length);
            }
            if (biomesOut != null && stream.biomesKernel != 0L && this.biomeTableBuf != 0L) {
                enqueueBiomes(stream, members);
                stream.biomesStage.clear().limit(biomesOut.length * 4);
                this.context.readInto(stream.queue, stream.biomesBuf, stream.biomesStage);
                stream.biomesStage.asIntBuffer().get(biomesOut, 0, biomesOut.length);
            }
            long took = System.nanoTime() - borrowed;
            this.dispatches.incrementAndGet();
            this.dispatchNanos.addAndGet(took);
            this.slowestNanos.accumulateAndGet(took, Math::max);
            if (PROFILE) {
                harvest(stream.events, stream.eventsUsed);
                profiledFillHostNanos.addAndGet(took);
                if (profiledFills.incrementAndGet() % PROFILE_EVERY == 0) reportProfile();
            }
        } finally {
            this.free.add(stream);
        }
    }

    @Override
    public void close() {
        for (Stream stream : this.streams) {
            stream.free();
        }
        this.context.close();
    }
}
