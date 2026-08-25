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

    private static final boolean enabled = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.useGpuAcceleration")
            .comment("""
                    Whether to evaluate density functions on the GPU via OpenCL.

                    Requires the density function compiler, which produces the graph this
                    compiles into an OpenCL kernel. Only the expensive interior of an
                    "interpolated" density function is sent to the device; everything else,
                    including any graph the compiler cannot express as a kernel, stays on the
                    CPU and generates identical terrain.

                    Results are bit-for-bit identical to the CPU path. That is a requirement
                    rather than an aspiration: a world generated with this on and later
                    extended with it off must line up at the chunk borders.

                    Devices without 64-bit float support are skipped, as are AMD GCN parts
                    (gfx6-gfx9), whose compilers crash on these kernels. The log says which
                    device was chosen and why any were passed over.

                    Default off, because measured it is currently a loss. Spawn-area generation
                    on a Ryzen 9 5900X with an RX 7900 XT took 16 s with this on and 12 s with
                    it off, repeatably. The kernels themselves are faster than the CPU -- the
                    terrain function by about seven times -- but only one of the eight density
                    functions in a vanilla world is expensive enough for that to outweigh the
                    dispatch, and the other seven pay ~440 us a launch to save less. Turning it
                    on today makes terrain slower; the log will still tell you the truth about
                    what each kernel did.
                    """)
            .getBoolean(false, false);

    static {
        Config.init();
    }

}
