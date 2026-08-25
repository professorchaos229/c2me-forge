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

import com.ishland.c2me.base.common.config.ConfigSystem;

public class Config {

    /**
     * Whether a kernel measured slower than the CPU is actually stopped.
     *
     * <p>Default off, deliberately. The measurement below is new and the decision it drives is
     * invisible from inside the game, so the sequence is: watch it be right for a while, then
     * turn it on.
     */
    public static final boolean disableSlowKernels = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuDisableSlowKernels")
            .comment("""
                    Whether to stop using an OpenCL kernel that measures slower than the CPU.

                    Not every density function is worth sending to a GPU. A large one compiles
                    into an enormous kernel, and register pressure can leave it slower than the
                    single worldgen thread that is waiting for it -- at which point the device
                    is costing terrain speed rather than adding it.

                    Each kernel is timed against the same positions computed on the CPU, and a
                    kernel that loses is a candidate to be dropped for the rest of the session.
                    Turning this on acts on that; leaving it off only reports it, if
                    gpuReportSlowKernels is set.
                    """)
            .getBoolean(false, false);

    /**
     * Whether the decision is logged when it is not acted on.
     *
     * <p>Default on. A measurement nobody sees is the same as no measurement, and this is the
     * only way to find out whether the rule would have made the right call before trusting it
     * with the actual switch.
     */
    public static final boolean reportSlowKernels = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuReportSlowKernels")
            .comment("""
                    Whether to log what gpuDisableSlowKernels would have done.

                    Independent of gpuDisableSlowKernels: with that off this reports the verdict
                    and changes nothing, which is how to find out whether the rule is making the
                    right call before letting it act. With both on, the log says what was
                    actually stopped.
                    """)
            .getBoolean(true, false);

    public static void init() {
        // intentionally empty; touching the class is what reads the config
    }

    private Config() {
    }

}
