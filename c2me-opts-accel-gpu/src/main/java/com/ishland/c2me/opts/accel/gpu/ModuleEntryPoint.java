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

package com.ishland.c2me.opts.accel.gpu;

import com.ishland.c2me.base.common.config.ConfigSystem;
import com.ishland.c2me.opts.accel.gpu.common.Config;

public class ModuleEntryPoint {

    public static final boolean enabled = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.useGpuAcceleration")
            .comment("""
                    Whether to run the noise stage of world generation on the GPU via OpenCL.

                    Requires the density function compiler, which produces the graph this
                    compiles into an OpenCL kernel. Two things go to the device: the corner
                    lattice an "interpolated" density function is evaluated at, and -- with
                    gpuFillBlocks on -- the per-block decision that follows it, aquifer and ore
                    veins included. Anything the compiler cannot express as a kernel stays on
                    the CPU and generates identical terrain.

                    Off by default: enable explicitly after testing your modpack on a
                    disposable world. Single precision is the normal GPU mode and may
                    differ from CPU terrain. The JVM property -Dc2me.gpu.fp64=true
                    enables double precision for verification; it is slower.

                    Devices without 64-bit float support and known problematic AMD GCN
                    devices are skipped. The log reports device selection.

                    Measured on a 283-mod pack, 4,225 chunks: 38-45 s with this on against
                    48-55 s with it off.
                    """)
            .getBoolean(false, false);

    static {
        Config.init();
    }

}
