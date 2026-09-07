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

package com.ishland.c2me.rewrites.chunksystem.common;

import com.ishland.c2me.base.common.GlobalExecutors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Why chunk generation stops getting faster, sampled while it runs.
 *
 * <p>Generation on this machine plateaus at roughly twelve threads' worth of work no matter how
 * many workers exist -- raising {@code globalExecutorParallelism} from 14 to 22 moved idle time
 * from 17% to 30.7% and throughput not at all. That number came from sampling thread states,
 * which says the workers are idle but not why, and three explanations fit equally well:
 *
 * <ol>
 *     <li><b>Nothing is eligible.</b> A chunk's step needs its neighbours at the previous step,
 *     so the number of simultaneously runnable tasks is bounded by the shape of the generation
 *     front rather than by cores. The queue would be empty.</li>
 *     <li><b>Lock contention.</b> A step that writes into its neighbours takes a lock over a
 *     square of chunks -- 3x3 for features -- and a task that cannot take its locks is put back
 *     rather than run. The queue would be deep while workers sit idle, and refusals would be a
 *     large share of lock attempts.</li>
 *     <li><b>The request front is too narrow</b>, which was tested separately by raising
 *     Chunky's in-flight cap from 50 to 600 and measuring no change.</li>
 * </ol>
 *
 * <p>The queue depth and the lock refusal rate tell the first two apart, and nothing else does.
 * Off unless {@code -Dc2me.schedStats=true}; the sampling itself is a few atomic reads a second.
 */
public final class SchedulerStats {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME scheduler");

    public static final boolean ENABLED = Boolean.getBoolean("c2me.schedStats");

    private static final long INTERVAL_MS = Long.getLong("c2me.schedStatsInterval", 1000L);

    private static volatile boolean started;

    private SchedulerStats() {
    }

    public static synchronized void start() {
        if (!ENABLED || started) return;
        started = true;
        Thread thread = new Thread(SchedulerStats::run, "c2me-sched-stats");
        thread.setDaemon(true);
        thread.start();
    }

    private static void run() {
        long[] previous = GlobalExecutors.prioritizedScheduler.lockStats();
        long[] previousParked = new long[]{0L, 0L};
        // Averages over the interval rather than instants, because a single sample of a queue
        // that empties and refills many times a second says very little.
        while (true) {
            long began = System.nanoTime();
            long queueSum = 0;
            long runningSum = 0;
            long peakQueue = 0;
            int samples = 0;
            while ((System.nanoTime() - began) / 1_000_000 < INTERVAL_MS) {
                int queue = GlobalExecutors.prioritizedScheduler.queueSize();
                queueSum += queue;
                peakQueue = Math.max(peakQueue, queue);
                runningSum += GlobalExecutors.prioritizedScheduler.runningTasks();
                samples++;
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (samples == 0) continue;

            long[] now = GlobalExecutors.prioritizedScheduler.lockStats();
            long taken = now[0] - previous[0];
            long refused = now[1] - previous[1];
            previous = now;
            long[] parkedNow = GlobalExecutors.prioritizedScheduler.parkedStats();
            long parkedNanos = parkedNow[0] - previousParked[0];
            long parkedWaits = parkedNow[1] - previousParked[1];
            previousParked = parkedNow;
            if (taken + refused == 0 && queueSum == 0 && runningSum == 0) continue;

            int workers = GlobalExecutors.prioritizedScheduler.workerCount();
            LOGGER.info(String.format(
                    "queue %.1f (peak %d), running %.1f/%d, locks %d taken %d refused (%.1f%% refused)",
                    queueSum / (double) samples, peakQueue,
                    runningSum / (double) samples, workers,
                    taken, refused,
                    taken + refused > 0 ? 100.0 * refused / (taken + refused) : 0.0)
                    + String.format(", parked %.2f s in %d waits (%.1f ms each)",
                    parkedNanos / 1.0e9, parkedWaits,
                    parkedWaits > 0 ? parkedNanos / (double) parkedWaits / 1.0e6 : 0.0));
        }
    }
}
