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

                    With gpuVanillaParity on (the default) results are bit-for-bit identical to
                    the CPU path -- verified at 82.7 million values against the CPU on a modded
                    overworld, zero differing. That matters because a world generated with this
                    on and later extended with it off must line up at the chunk borders.

                    Devices without 64-bit float support are skipped, as are AMD GCN parts
                    (gfx6-gfx9), whose compilers crash on these kernels. The log says which
                    device was chosen and why any were passed over.

                    On by default. Kernels run in single precision, always -- there is no
                    longer a switch for it. The terrain that produces is not bit-for-bit
                    vanilla's, but the difference was measured block for block against the CPU
                    path: 16 blocks in 233,968,719, every one of them a block whose density sat
                    within a millionth of the solid-or-air threshold. This pack's own feature
                    placement differs in roughly a third of its chunks between two identical
                    CPU-only runs, so the precision difference is far below the variation the
                    game already has against itself.

                    Measured on a 283-mod pack, 4,225 chunks: 38-45 s with this on against
                    48-55 s with it off.
                    """)
            .getBoolean(true, false);

    static {
        Config.init();
    }

}
