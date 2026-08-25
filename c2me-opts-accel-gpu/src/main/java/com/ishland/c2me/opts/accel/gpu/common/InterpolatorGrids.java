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
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ast.EvalType;
import com.ishland.c2me.opts.dfc.common.ast.opto.OptoPasses;
import com.ishland.c2me.opts.dfc.common.ducks.IFastCacheLike;
import com.ishland.c2me.opts.dfc.common.gen.CacheLikeAsts;
import com.ishland.c2me.opts.dfc.common.gen.jvm.vif.EachApplierVanillaInterface;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * One chunk's interpolator corner grids, computed on the GPU up front.
 *
 * <p>Vanilla fills these a column at a time: forty-nine values, twenty-five times, per
 * interpolator per chunk. Forty-nine positions is far too few to launch a kernel for, and even
 * merged across every worldgen thread at once it would not add up to a worthwhile dispatch. So
 * the whole chunk's lattice is computed in one request instead -- 5 x 5 x 49 with vanilla's cell
 * size and a 384-block world -- and {@code fillSlice} then copies columns out of it.
 *
 * <h2>Why the interpolator, and not the final density</h2>
 *
 * <p>Because that is where the work is. An {@code interpolated} density function evaluates its
 * contents only at the eight corners of each cell and trilinearly blends between them; every
 * per-block value downstream is arithmetic over that blend. A chunk holds 98,304 block positions
 * but only 1,225 corner positions, and all the noise lives at the corners. Sending the per-block
 * arithmetic to the device instead would move sixty times the data to do the cheap half of the
 * work -- and could not reproduce the blend anyway, since no single position produces it.
 */
public final class InterpolatorGrids {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    private final NoiseChunk.NoiseInterpolator[] interpolators;

    /** One flattened corner grid per interpolator, or null where that one stays on the CPU. */
    private final double[][] grids;

    private final int firstCellX;
    private final int firstCellZ;
    private final int cellCountXZ;
    private final int cellCountY;
    private final int cellWidth;

    private InterpolatorGrids(NoiseChunk.NoiseInterpolator[] interpolators, double[][] grids,
                              int firstCellX, int firstCellZ, int cellCountXZ, int cellCountY,
                              int cellWidth) {
        this.interpolators = interpolators;
        this.grids = grids;
        this.firstCellX = firstCellX;
        this.firstCellZ = firstCellZ;
        this.cellCountXZ = cellCountXZ;
        this.cellCountY = cellCountY;
        this.cellWidth = cellWidth;
    }

    /**
     * Computes every interpolator's corner grid for this chunk.
     *
     * @return null if nothing could be computed on the device, in which case the caller should
     *         not consult this again for the chunk
     */
    public static InterpolatorGrids prepare(List<NoiseChunk.NoiseInterpolator> interpolators,
                                            Map<DensityFunction, DensityFunction> wrapped,
                                            int firstCellX, int firstCellZ, int cellNoiseMinY,
                                            int cellCountXZ, int cellCountY,
                                            int cellWidth, int cellHeight) {
        if (interpolators.isEmpty()) return null;
        if (GpuBackend.device() == null) return null;

        int side = cellCountXZ + 1;
        int height = cellCountY + 1;
        int count = side * side * height;

        int[] xs = new int[count];
        int[] ys = new int[count];
        int[] zs = new int[count];
        int at = 0;
        for (int xi = 0; xi < side; xi++) {
            int blockX = (firstCellX + xi) * cellWidth;
            for (int zi = 0; zi < side; zi++) {
                int blockZ = (firstCellZ + zi) * cellWidth;
                for (int yi = 0; yi < height; yi++) {
                    xs[at] = blockX;
                    ys[at] = (cellNoiseMinY + yi) * cellHeight;
                    zs[at] = blockZ;
                    at++;
                }
            }
        }

        NoiseChunk.NoiseInterpolator[] array =
                interpolators.toArray(NoiseChunk.NoiseInterpolator[]::new);
        double[][] grids = new double[array.length][];
        boolean any = false;
        for (int i = 0; i < array.length; i++) {
            AstNode graph = graphOf(array[i], wrapped);
            if (graph == null) continue;
            GpuBackend.CoalescedProgram program = GpuBackend.programFor(graph, "interpolated density");
            if (program == null) continue;
            if (SlowKernelGuard.isDisabled(program)) {
                GpuBackend.countCpuFill();
                continue;
            }

            double[] grid = new double[count];
            if (program.coalescer().submit(xs, ys, zs, grid, count)) {
                grids[i] = grid;
                any = true;
                GpuBackend.countGpuFill();
                if (SlowKernelGuard.wantsSample(program)) {
                    sampleCpu(program, array[i], xs, ys, zs, count);
                }
            } else {
                GpuBackend.countCpuFill();
            }
        }
        if (!any) return null;
        return new InterpolatorGrids(array, grids, firstCellX, firstCellZ, cellCountXZ,
                cellCountY, cellWidth);
    }

    /**
     * Computes the same grid on the CPU and times it, so the two can be compared.
     *
     * <p>Only for the first few grids of each kernel: after that the verdict is in and this
     * stops. {@code EvalType.NORMAL} rather than {@code INTERPOLATION} keeps vanilla's per-chunk
     * caches out of the measurement, which is both the fair comparison to a kernel that has no
     * caches and the safe one -- this runs before the interpolation loop has started, where
     * asking those caches for a value is not a sensible question.
     *
     * <p>Any failure here costs the measurement, not the chunk: the GPU grid is already computed
     * and the caller does not depend on this.
     */
    private static void sampleCpu(GpuBackend.CoalescedProgram program,
                                  NoiseChunk.NoiseInterpolator interpolator,
                                  int[] xs, int[] ys, int[] zs, int count) {
        try {
            DensityFunction cpu = ((IFastCacheLike) interpolator).c2me$getDelegate();
            if (cpu == null) return;
            double[] reference = new double[count];
            long began = System.nanoTime();
            cpu.fillArray(reference, new EachApplierVanillaInterface(xs, ys, zs, EvalType.NORMAL));
            SlowKernelGuard.recordCpu(program, System.nanoTime() - began, count,
                    "interpolated density");
        } catch (Throwable t) {
            warnOnce("could not time the CPU reference for a kernel; it will not be assessed: "
                    + t);
        }
    }

    /**
     * Copies one column of precomputed values, or reports that there is none.
     *
     * <p>The column is identified by the position the sampler is already standing at, which
     * {@code fillSlice} sets before every call. Anything that does not land exactly on the
     * lattice, or on an interpolator that stayed on the CPU, returns false and is filled the
     * ordinary way.
     */
    public boolean fillColumn(NoiseChunk.NoiseInterpolator interpolator, double[] target,
                              int cellStartBlockX, int cellStartBlockZ) {
        if (target.length != this.cellCountY + 1) return false;

        int index = -1;
        for (int i = 0; i < this.interpolators.length; i++) {
            if (this.interpolators[i] == interpolator) {
                index = i;
                break;
            }
        }
        if (index < 0 || this.grids[index] == null) return false;

        int xi = Math.floorDiv(cellStartBlockX, this.cellWidth) - this.firstCellX;
        int zi = Math.floorDiv(cellStartBlockZ, this.cellWidth) - this.firstCellZ;
        if (xi < 0 || zi < 0 || xi > this.cellCountXZ || zi > this.cellCountXZ) return false;

        int height = this.cellCountY + 1;
        int offset = (xi * (this.cellCountXZ + 1) + zi) * height;
        System.arraycopy(this.grids[index], offset, target, 0, height);
        return true;
    }

    /**
     * The AST for what an interpolator evaluates at its corners.
     *
     * <p>The interpolator's delegate is the compiled function, which has no AST to give back --
     * it is bytecode by then. What it does keep is the density function it was compiled from,
     * held for the blending fallback path, and that is an ordinary vanilla graph the frontend
     * can read. Optimising with the OpenCL pass set matters: it strips caches nested inside a
     * flat cache, which are redundant once the position has been quantised and would otherwise
     * turn into generated code that does nothing.
     */
    /**
     * Graphs already optimised for OpenCL, by the recorded graph they were optimised from.
     *
     * <p>Keyed on the graph rather than on the marker holding it, and that is not a detail.
     * Markers are records: mapping the router copies them, so every chunk brings a new marker
     * object for the same density function. Keying on those would miss every time -- optimising
     * again, producing an equal-but-distinct graph, and building a whole second program with its
     * own device context and its own dispatch queue for it. The recorded graph, by contrast, is
     * one object shared by every copy, so this hits from the second chunk onwards and every
     * chunk of a dimension ends up feeding the same program.
     */
    private static final Map<Object, Object> GRAPH_CACHE = new MapMaker().weakKeys().makeMap();

    /** Placeholder for "this one has no usable graph", since the map will not hold null. */
    private static final Object NO_GRAPH = new Object();

    private static final java.util.Set<String> warned =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** One line per distinct reason. Every chunk hits the same one, and once is enough. */
    private static void warnOnce(String message) {
        if (warned.add(message)) LOGGER.warn("{}", message);
    }

    /**
     * The graph an interpolator interpolates.
     *
     * <p>Getting here is more roundabout than it looks like it should be, because by the time a
     * chunk exists the graph has been compiled away. The interpolator's delegate is a compiled
     * function -- two method handles -- and its blending fallback is the interpolator itself, so
     * following either leads back where it started.
     *
     * <p>What survives is the {@code interpolated} marker. NoiseChunk keeps the map from marker
     * to wrapper that it built, so inverting that finds the marker, and the compiler recorded
     * each marker's graph on the way past. Two hops, both of them stable for the lifetime of the
     * dimension.
     */
    private static AstNode graphOf(NoiseChunk.NoiseInterpolator interpolator,
                                   Map<DensityFunction, DensityFunction> wrapped) {
        IFastCacheLike marker = null;
        for (Map.Entry<DensityFunction, DensityFunction> entry : wrapped.entrySet()) {
            if (entry.getValue() == interpolator && entry.getKey() instanceof IFastCacheLike key) {
                marker = key;
                break;
            }
        }
        if (marker == null) {
            // Both halves of the route can fail, and they mean different things: this one says
            // the chunk built the interpolator from something other than a marker the compiler
            // knows, which is a structural surprise worth naming rather than a missing binding.
            warnOnce("no marker maps to this interpolator; it stays on the CPU");
            return null;
        }

        AstNode raw = CacheLikeAsts.get(marker);
        if (raw == null) {
            warnOnce("the density function compiler recorded no graph for "
                    + marker.getClass().getName() + "; it stays on the CPU");
            return null;
        }

        Object cached = GRAPH_CACHE.get(raw);
        if (cached != null) return cached == NO_GRAPH ? null : (AstNode) cached;

        AstNode graph;
        try {
            // The OpenCL pass set matters: it strips caches nested inside a flat cache, which
            // are redundant once the position has been quantised and would otherwise turn into
            // generated code that does nothing.
            graph = OptoPasses.optimizeOCL(raw).optimized();
        } catch (Throwable t) {
            LOGGER.warn("Could not read an interpolated density function; it stays on the CPU", t);
            graph = null;
        }
        GRAPH_CACHE.put(raw, graph == null ? NO_GRAPH : graph);
        return graph;
    }
}
