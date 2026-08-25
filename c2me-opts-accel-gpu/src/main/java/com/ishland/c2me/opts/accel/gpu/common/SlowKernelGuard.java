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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decides, per kernel, whether the device is actually beating the CPU at it.
 *
 * <p>Not every density function is worth sending to a GPU, and the difference is enormous rather
 * than marginal. Measured on gfx1100: seven small kernels ran at 20-28 million positions a
 * second, while the overworld terrain function -- a megabyte of generated source with twenty-one
 * noise samplers -- managed 2.1, against 2.4 for a single CPU thread. That kernel took 58% of
 * all GPU time to produce 10% of the positions, and every chunk that waited on it finished later
 * than it would have with no GPU at all.
 *
 * <h2>The test</h2>
 *
 * <p>A kernel is compared against <em>one</em> CPU thread, not against all of them, and the
 * reason is worth being clear about. The calling thread blocks on the dispatch. If the kernel is
 * slower than that thread computing it directly, the chunk finishes later and nothing anywhere
 * gained -- a loss under any reading. If it is faster, the thread is released early and the rest
 * of the pool is free for structures, features and lighting, which is the whole point. Whether
 * the device also beats eleven threads in aggregate is a different and much harder question, and
 * not the one that decides if a kernel is doing harm.
 *
 * <p>The CPU side is measured, not assumed: the first {@link #SAMPLES} grids of each kernel are
 * computed both ways, on the same positions, on the same thread. {@code EvalType.NORMAL} is used
 * so vanilla's per-chunk caches stay out of it, which is the fair comparison to a kernel that
 * has none.
 *
 * <h2>Acting on it</h2>
 *
 * <p>Two settings, on purpose. {@code gpuDisableSlowKernels} decides whether a losing kernel is
 * actually dropped; {@code gpuReportSlowKernels} decides whether the verdict is logged. They are
 * independent so the default -- report, do not act -- shows whether this rule makes the right
 * call before it is trusted to make it silently.
 */
public final class SlowKernelGuard {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Grids computed both ways per kernel before a verdict is formed. */
    public static final int SAMPLES = Integer.getInteger("c2me.gpu.cpuSamples", 16);

    /** Dispatches needed before the GPU rate means anything; the first ones carry warm-up. */
    public static final int MIN_DISPATCHES = Integer.getInteger("c2me.gpu.verdictDispatches", 8);

    /**
     * A ceiling on sampling, for the case where a verdict never becomes possible.
     *
     * <p>A kernel whose batches are always declined never dispatches, so its GPU rate stays
     * unknown however long this waits. Without a cap it would double the CPU work on that kernel
     * forever, which is a worse outcome than never judging it.
     */
    public static final int MAX_SAMPLES = Integer.getInteger("c2me.gpu.cpuSamplesMax", 512);

    /**
     * How much faster than one CPU thread a kernel has to be to keep its place.
     *
     * <p>One, by default: break-even. Anything above break-even releases the calling thread
     * early, and there is no reason to insist on a margin for that.
     */
    public static final double MARGIN =
            Double.parseDouble(System.getProperty("c2me.gpu.slowKernelMargin", "1.0"));

    private static final Map<Object, Record> RECORDS = new ConcurrentHashMap<>();

    private SlowKernelGuard() {
    }

    private static final class Record {
        final AtomicLong cpuNanos = new AtomicLong();
        final AtomicLong cpuValues = new AtomicLong();
        final AtomicInteger samples = new AtomicInteger();
        volatile boolean decided;
        volatile boolean slow;
    }

    private static Record record(Object program) {
        return RECORDS.computeIfAbsent(program, ignored -> new Record());
    }

    /**
     * True while this kernel still needs its CPU reference measured.
     *
     * <p>Sampling continues until a verdict exists, not until {@link #SAMPLES} is reached, and
     * that distinction was worth a wasted run. The two sides become ready at different times:
     * the first sixteen grids are taken within a second or two of a world loading, while the
     * dispatches they were batched into may not have completed yet. Stopping at the sample count
     * left the kernel with enough CPU data, too little GPU data, and no reason to ever look
     * again -- so nothing was ever decided.
     */
    public static boolean wantsSample(Object program) {
        Record r = record(program);
        return !r.decided && r.samples.get() < MAX_SAMPLES;
    }

    /** Records one CPU reference and forms the verdict once there is enough of both sides. */
    public static void recordCpu(GpuBackend.CoalescedProgram program, long nanos, int values,
                                 String what) {
        Record r = record(program);
        r.cpuNanos.addAndGet(nanos);
        r.cpuValues.addAndGet(values);
        if (r.samples.incrementAndGet() < SAMPLES || r.decided) return;

        // Both conditions are retried on every later sample rather than checked once, because
        // the GPU side usually is not ready yet the first time this is reached.
        long[] gpu = program.coalescer().stats();
        if (gpu[0] < MIN_DISPATCHES || gpu[5] <= 0) return;

        double gpuRate = gpu[1] / (gpu[5] / 1e9);
        double cpuRate = r.cpuValues.get() / (r.cpuNanos.get() / 1e9);
        synchronized (r) {
            if (r.decided) return;
            r.slow = gpuRate < cpuRate * MARGIN;
            r.decided = true;
        }
        announce(what, gpuRate, cpuRate, r.slow);
    }

    private static void announce(String what, double gpuRate, double cpuRate, boolean slow) {
        if (!slow) {
            if (Config.reportSlowKernels) {
                LOGGER.info("{}: GPU {} M pos/s against {} M pos/s on one CPU thread; keeping it",
                        what, round(gpuRate), round(cpuRate));
            }
            return;
        }
        if (Config.disableSlowKernels) {
            LOGGER.warn("{}: GPU {} M pos/s against {} M pos/s on one CPU thread; "
                            + "dropping this kernel for the rest of the session",
                    what, round(gpuRate), round(cpuRate));
        } else if (Config.reportSlowKernels) {
            LOGGER.warn("{}: GPU {} M pos/s against {} M pos/s on one CPU thread; "
                            + "this kernel is costing terrain speed and WOULD BE DROPPED, but "
                            + "vanillaWorldGenOptimizations.gpuDisableSlowKernels is off, so it "
                            + "keeps running",
                    what, round(gpuRate), round(cpuRate));
        }
    }

    private static String round(double rate) {
        return String.format("%.1f", rate / 1e6);
    }

    /**
     * Whether this kernel should be skipped.
     *
     * <p>Returns true only when a verdict has been reached, it was against the kernel, and the
     * setting says to act. With the setting off this is always false however bad the verdict --
     * the log line is the only effect.
     */
    public static boolean isDisabled(Object program) {
        if (!Config.disableSlowKernels) return false;
        Record r = RECORDS.get(program);
        return r != null && r.decided && r.slow;
    }
}
