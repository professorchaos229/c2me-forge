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

import java.util.concurrent.atomic.AtomicLong;

/**
 * Compares GPU columns against the CPU while the game generates terrain.
 *
 * <p>Off by default, since it does all the work twice. On, it is the only check that covers the
 * density functions a real world actually loaded -- every other parity test here runs against
 * graphs written for the test, and no test written in advance can cover a datapack it has never
 * seen. Enable with {@code -Dc2me.gpu.verify=true} while pregenerating, and read the log.
 *
 * <p>The comparison is on the bit pattern. There is no tolerance to set, because there is no
 * amount of divergence that is acceptable: a value that differs in the last place still puts a
 * block boundary in a different place, and a world half-generated on each path would not line
 * up with itself.
 */
public final class GpuVerification {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    public static final boolean ENABLED = Boolean.getBoolean("c2me.gpu.verify");

    private static final AtomicLong compared = new AtomicLong();
    private static final AtomicLong mismatched = new AtomicLong();
    private static final AtomicLong reported = new AtomicLong();

    /**
     * Time the CPU spent producing the reference values, and how many it produced.
     *
     * <p>This is the comparison that decides whether any of this is worth doing, and it is only
     * available while verifying, because that is the one time both paths compute the same
     * positions. One worldgen thread's rate: multiplying by the thread count to get an aggregate
     * assumes linear scaling, which is an extrapolation and should be labelled as one.
     */
    private static final AtomicLong cpuNanos = new AtomicLong();
    private static final AtomicLong cpuValues = new AtomicLong();

    /** Stop flooding the log; the first handful of mismatches say everything the rest would. */
    private static final long REPORT_LIMIT = 16;

    private GpuVerification() {
    }

    public static void compare(double[] gpu, double[] cpu, int blockX, int blockZ) {
        compared.addAndGet(gpu.length);
        for (int i = 0; i < gpu.length; i++) {
            if (Double.doubleToRawLongBits(gpu[i]) != Double.doubleToRawLongBits(cpu[i])) {
                mismatched.incrementAndGet();
                if (reported.getAndIncrement() < REPORT_LIMIT) {
                    LOGGER.error("GPU/CPU density mismatch at column ({}, {}) index {}: "
                                    + "gpu={} cpu={}", blockX, blockZ, i, gpu[i], cpu[i]);
                }
            }
        }
    }

    /** Compared values, then mismatched ones. */
    public static long[] counts() {
        return new long[]{compared.get(), mismatched.get()};
    }

    /** Records what the CPU reference cost, for the one comparison that decides the question. */
    public static void recordCpu(long nanos, int values) {
        cpuNanos.addAndGet(nanos);
        cpuValues.addAndGet(values);
    }

    public static String describe() {
        long[] c = counts();
        if (c[0] == 0) return "verification on, nothing compared yet";
        double seconds = cpuNanos.get() / 1e9;
        return String.format("verification: %d values compared, %d differ; "
                        + "CPU reference %.1f M pos/s on one thread",
                c[0], c[1], seconds > 0 ? cpuValues.get() / seconds / 1e6 : 0.0);
    }
}
