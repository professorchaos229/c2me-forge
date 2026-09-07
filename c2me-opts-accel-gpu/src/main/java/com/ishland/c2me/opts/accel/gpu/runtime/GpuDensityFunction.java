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

import com.ishland.c2me.opts.dfc.common.gen.jvm.vif.EachApplierVanillaInterface;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.locks.ReentrantLock;

/**
 * A density function that evaluates batches on the GPU and single points on the CPU.
 *
 * <p>The split is deliberate. A kernel launch plus two buffer transfers costs far more than
 * evaluating one position on the CPU, so {@link #compute} always delegates; only
 * {@link #fillArray}, which vanilla calls with a whole slice of the noise grid at once, is
 * worth dispatching. Below {@link #MIN_BATCH} even that is not worth it.
 *
 * <p>The delegate is not a fallback of last resort but a required half of the design: it also
 * covers every case the GPU path declines, and it is the reference the parity harness compares
 * against.
 */
public final class GpuDensityFunction implements DensityFunction {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * Batches smaller than this stay on the CPU.
     *
     * <p>Measured on gfx1100 with a representative graph. Fixed cost per dispatch is about
     * 210 us; throughput saturates near 173 M positions/s:
     *
     * <pre>
     *       1,024 pos:    4.9 M pos/s  ( 209 us)
     *       4,096 pos:   18.4 M pos/s  ( 222 us)
     *      16,384 pos:   63.4 M pos/s  ( 258 us)
     *      65,536 pos:  105.1 M pos/s  ( 624 us)
     *     262,144 pos:  170.9 M pos/s  (1534 us)
     *   1,048,576 pos:  173.1 M pos/s  (6060 us)
     * </pre>
     *
     * <p>The shape of that curve is the important part. Up to about 16k positions the dispatch
     * cost barely moves, which means almost all of it is fixed overhead and almost none is
     * compute -- the card is idle most of the time. Past 65k the cost starts tracking the work,
     * and by 262k it has saturated.
     *
     * <p>Consequence for the integration: one chunk's noise grid is only a few thousand cell
     * corners, which sits at the far left of that table where the GPU is throwing away most of
     * its capacity. Batching on the order of 16 to 64 chunks per dispatch reaches 63-105 M
     * pos/s; a single chunk reaches perhaps 5-20. Per-chunk dispatch is therefore not a tuning
     * choice that can be fixed later, it is the difference between this being worth doing and
     * not.
     */
    public static final int MIN_BATCH = Integer.getInteger("c2me.gpu.minBatch", 4096);

    private final DensityFunction delegate;
    private final CLDensityProgram program;

    /** One command queue is serial; worldgen calls this from several threads. */
    private final ReentrantLock lock = new ReentrantLock();

    private int[] xs = new int[0];
    private int[] ys = new int[0];
    private int[] zs = new int[0];

    public GpuDensityFunction(DensityFunction delegate, CLDensityProgram program) {
        this.delegate = delegate;
        this.program = program;
    }

    @Override
    public double compute(FunctionContext context) {
        return this.delegate.compute(context);
    }

    @Override
    public void fillArray(double[] densities, ContextProvider applier) {
        int count = densities.length;
        if (count < MIN_BATCH || count > this.program.maxBatch()) {
            this.delegate.fillArray(densities, applier);
            return;
        }

        this.lock.lock();
        try {
            ensureCapacity(count);
            gatherPositions(applier, count);
            this.program.evaluate(this.xs, this.ys, this.zs, densities, count);
        } catch (Throwable t) {
            // A device that starts failing mid-session must not take worldgen down with it.
            // Falling back keeps the world generating; the log is what makes it visible.
            LOGGER.warn("GPU evaluation failed; falling back to CPU for this batch", t);
            this.delegate.fillArray(densities, applier);
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Reads the batch's positions.
     *
     * <p>The DFC's own applier already holds them as three int arrays, so that case is a copy
     * rather than {@code count} virtual calls each allocating a context object.
     */
    private void gatherPositions(ContextProvider applier, int count) {
        if (applier instanceof EachApplierVanillaInterface vif) {
            System.arraycopy(vif.getX(), 0, this.xs, 0, count);
            System.arraycopy(vif.getY(), 0, this.ys, 0, count);
            System.arraycopy(vif.getZ(), 0, this.zs, 0, count);
            return;
        }
        for (int i = 0; i < count; i++) {
            FunctionContext context = applier.forIndex(i);
            this.xs[i] = context.blockX();
            this.ys[i] = context.blockY();
            this.zs[i] = context.blockZ();
        }
    }

    private void ensureCapacity(int count) {
        if (this.xs.length >= count) return;
        this.xs = new int[count];
        this.ys = new int[count];
        this.zs = new int[count];
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        // Rewriting the graph invalidates the compiled kernel, so hand back the plain delegate
        // and let the caller recompile if it still wants acceleration.
        return this.delegate.mapAll(visitor);
    }

    @Override
    public double minValue() {
        return this.delegate.minValue();
    }

    @Override
    public double maxValue() {
        return this.delegate.maxValue();
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        // Never serialised: this wrapper is installed at runtime over an already-decoded graph.
        throw new UnsupportedOperationException("GpuDensityFunction is not serialisable");
    }
}
