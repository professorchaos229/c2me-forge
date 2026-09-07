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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Where the time in one GPU dispatch actually goes.
 *
 * <p>"The GPU is slower than the CPU" is a conclusion, not a diagnosis. It could be the kernel,
 * the two transfers, the launch overhead, or a worker thread waiting for a free stream while the
 * device sits idle -- and those have entirely different answers. This splits a dispatch into the
 * stages a caller passes through and reports each as a share of the whole, so the next decision is
 * made against a breakdown rather than a single ratio.
 *
 * <p>Off unless {@code -Dc2me.gpu.profilePipeline=true}. Collecting it means enabling OpenCL
 * command-queue profiling and waiting on events, which perturbs the thing being measured; that is
 * acceptable for a diagnostic run and not for normal play.
 *
 * <h2>Reading the two clocks</h2>
 *
 * <p>Host stages are wall time on the calling worker thread: what worldgen actually waits for.
 * Device stages come from OpenCL event timestamps, which are the device's own clock and only
 * describe work once it reaches the device. The gap between them is the interesting part -- if
 * host wait greatly exceeds device busy, the device is not the bottleneck and nothing about the
 * kernel will fix it.
 */
public final class PipelineProfile {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    public static final boolean ENABLED = Boolean.getBoolean("c2me.gpu.profilePipeline");

    /** How many dispatches between reports. */
    private static final int REPORT_EVERY =
            Integer.getInteger("c2me.gpu.profileEvery", 20000);

    // --- host-side stages, nanoseconds, summed across all worker threads ------------------

    public static final int HOST_WAIT_STREAM = 0;   // blocked waiting for a free stream
    public static final int HOST_STAGE_IN = 1;      // int[] -> pinned staging buffer
    public static final int HOST_ENQUEUE = 2;       // the four clEnqueue* calls that do not block
    public static final int HOST_WAIT_RESULT = 3;   // the blocking read: device work happens here
    public static final int HOST_COPY_OUT = 4;      // staging buffer -> double[]
    private static final int HOST_STAGES = 5;

    private static final String[] HOST_NAMES = {
            "wait for free stream", "stage positions in", "enqueue (non-blocking)",
            "wait for result (device)", "copy result out",
    };

    // --- device-side stages, nanoseconds, from OpenCL event timestamps --------------------

    public static final int DEV_WRITE = 0;          // host -> device, the three position buffers
    public static final int DEV_KERNEL = 1;         // the kernel itself
    public static final int DEV_READ = 2;           // device -> host, the results
    private static final int DEV_STAGES = 3;

    private static final String[] DEV_NAMES = {"upload positions", "kernel", "download results"};

    /** Queued-to-start, which is launch latency rather than work: the cost of asking. */
    public static final int DEV_LATENCY = 3;

    private static final AtomicLongArray HOST = new AtomicLongArray(HOST_STAGES);
    private static final AtomicLongArray DEVICE = new AtomicLongArray(DEV_STAGES + 1);
    private static final AtomicLong DISPATCHES = new AtomicLong();
    private static final AtomicLong POSITIONS = new AtomicLong();

    private PipelineProfile() {
    }

    public static void addHost(int stage, long nanos) {
        if (ENABLED) HOST.addAndGet(stage, nanos);
    }

    public static void addDevice(int stage, long nanos) {
        if (ENABLED) DEVICE.addAndGet(stage, nanos);
    }

    /** Call once per completed dispatch; reports periodically. */
    public static void countDispatch(int positions) {
        if (!ENABLED) return;
        POSITIONS.addAndGet(positions);
        if (DISPATCHES.incrementAndGet() % REPORT_EVERY == 0) {
            LOGGER.info("{}", describe());
        }
    }

    public static String describe() {
        long dispatches = DISPATCHES.get();
        if (dispatches == 0) return "GPU pipeline: no dispatches yet";
        long positions = POSITIONS.get();

        long hostTotal = 0;
        for (int i = 0; i < HOST_STAGES; i++) hostTotal += HOST.get(i);
        long deviceTotal = 0;
        for (int i = 0; i < DEV_STAGES; i++) deviceTotal += DEVICE.get(i);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                "GPU pipeline over %,d dispatches (%,d positions, %.0f per dispatch):%n",
                dispatches, positions, positions / (double) dispatches));

        sb.append("  host thread time (what worldgen waits for):\n");
        for (int i = 0; i < HOST_STAGES; i++) {
            long v = HOST.get(i);
            sb.append(String.format("    %-26s %8.1f us/dispatch  %5.1f%%%n",
                    HOST_NAMES[i], v / 1e3 / dispatches, hostTotal == 0 ? 0 : 100.0 * v / hostTotal));
        }
        sb.append(String.format("    %-26s %8.1f us/dispatch%n",
                "TOTAL", hostTotal / 1e3 / dispatches));

        if (deviceTotal > 0) {
            sb.append("  device time (OpenCL event timestamps):\n");
            for (int i = 0; i < DEV_STAGES; i++) {
                long v = DEVICE.get(i);
                sb.append(String.format("    %-26s %8.1f us/dispatch  %5.1f%%%n",
                        DEV_NAMES[i], v / 1e3 / dispatches, 100.0 * v / deviceTotal));
            }
            sb.append(String.format("    %-26s %8.1f us/dispatch%n",
                    "TOTAL busy", deviceTotal / 1e3 / dispatches));
            sb.append(String.format("    %-26s %8.1f us/dispatch%n",
                    "queued->start latency", DEVICE.get(DEV_LATENCY) / 1e3 / dispatches));
            // The share of what the worker waited for that the device was actually busy. A low
            // number means the answer is not in the kernel.
            sb.append(String.format("  device busy is %.1f%% of host wall time%n",
                    hostTotal == 0 ? 0 : 100.0 * deviceTotal / hostTotal));
        }
        return sb.toString();
    }
}
