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
import com.ishland.c2me.opts.dfc.common.ast.McToAst;
import com.ishland.c2me.opts.dfc.common.ast.opto.OptoPasses;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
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

            double[] grid = new double[count];
            if (program.coalescer().submit(xs, ys, zs, grid, count)) {
                grids[i] = grid;
                any = true;
                GpuBackend.countGpuFill();
            } else {
                GpuBackend.countCpuFill();
            }
        }
        if (!any) return null;
        return new InterpolatorGrids(array, grids, firstCellX, firstCellZ, cellCountXZ,
                cellCountY, cellWidth);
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
     * ASTs already built, by the density function they came from.
     *
     * <p>Rebuilding the AST and running the optimiser to a fixpoint for every chunk would cost
     * more than the kernel saves. Identity keys, because two graphs that are equal still have
     * the same AST and this only needs to catch the common case of the same object coming back
     * chunk after chunk; weak keys, so an unloaded dimension's density functions can be
     * collected along with everything else they hold.
     */
    private static final Map<DensityFunction, Object> AST_CACHE =
            new MapMaker().weakKeys().makeMap();

    /** Placeholder for "this one has no usable AST", since the map will not hold null. */
    private static final Object NO_GRAPH = new Object();

    /**
     * The vanilla density function an interpolator interpolates.
     *
     * <p>Not the interpolator's own delegate: by this point that is the compiled function, which
     * is bytecode and has no graph to give back. Its blending fallback is no use either -- when
     * the chunk maps the router, the fallback is re-mapped through the chunk's own visitor, so
     * it comes back holding this very interpolator.
     *
     * <p>What is untouched is the {@code interpolated} marker the interpolator was built from.
     * NoiseChunk keeps the marker-to-wrapper map it used, so inverting that finds the marker,
     * and the marker still holds the plain vanilla function it was written around. That is the
     * graph, before compilation and before any per-chunk wrapping, which is exactly what a
     * kernel can be generated from.
     */
    private static AstNode graphOf(NoiseChunk.NoiseInterpolator interpolator,
                                   Map<DensityFunction, DensityFunction> wrapped) {
        DensityFunction delegate = null;
        for (Map.Entry<DensityFunction, DensityFunction> entry : wrapped.entrySet()) {
            if (entry.getValue() == interpolator
                    && entry.getKey() instanceof DensityFunctions.MarkerOrMarked marker) {
                delegate = marker.wrapped();
                break;
            }
        }
        if (delegate == null) return null;

        Object cached = AST_CACHE.get(delegate);
        if (cached != null) return cached == NO_GRAPH ? null : (AstNode) cached;

        AstNode graph;
        try {
            // The OpenCL pass set matters here: it strips caches nested inside a flat cache,
            // which are redundant once the position has been quantised and would otherwise turn
            // into generated code that does nothing.
            graph = OptoPasses.optimizeOCL(McToAst.toAst(delegate)).optimized();
        } catch (Throwable t) {
            LOGGER.warn("Could not read an interpolated density function; it stays on the CPU", t);
            graph = null;
        }
        AST_CACHE.put(delegate, graph == null ? NO_GRAPH : graph);
        return graph;
    }
}
