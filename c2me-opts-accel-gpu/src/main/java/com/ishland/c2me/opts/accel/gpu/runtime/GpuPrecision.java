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

/**
 * The precision the kernels are built in: single, always.
 *
 * <p>There used to be a choice, and two config keys to make it with. The double-precision mode
 * existed to guarantee that GPU terrain matched the CPU bit for bit, on the assumption that
 * anything less would show as seams where a chunk fell back to the CPU. That assumption was
 * finally measured, block for block, over a 283-mod pack: <b>16 blocks in 233,968,719
 * differed</b>, one in fourteen million, and every one of them had a density within a millionth
 * of the solid-or-air threshold -- the only place a last-place rounding difference can change an
 * answer. The same pack's feature placement differs in roughly a third of its chunks between two
 * identical CPU-only runs, so the precision difference sits four orders of magnitude below the
 * noise the game already makes against itself.
 *
 * <p>What the guarantee cost was not small: a consumer GPU runs FP64 at a fraction of its FP32
 * rate -- 1/32 on an RX 7900 XT -- which made the device slower than the CPU it was meant to
 * relieve, 77 s against 55 s on that pack. Single precision is 38-45 s.
 *
 * <p>So the choice is gone and single precision is unconditional. {@code -Dc2me.gpu.fp64=true}
 * still forces double precision, undocumented and unsupported, because the bit-exact comparison
 * against the CPU path is how this module's kernels are verified and that check needs a mode
 * where the two are meant to agree exactly.
 */
public final class GpuPrecision {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Whether kernels use 32-bit floats. True unless the verification escape hatch is set. */
    public static final boolean SINGLE = !Boolean.getBoolean("c2me.gpu.fp64");

    static {
        if (!SINGLE) {
            LOGGER.warn("GPU kernels forced to DOUBLE precision by c2me.gpu.fp64. This exists to "
                    + "verify the kernels against the CPU path and is much slower; unset it "
                    + "unless that is what you are doing.");
        }
    }

    public static String buildOptions() {
        if (SINGLE) {
            // No -cl-fp32-correctly-rounded-divide-sqrt: correct rounding of division only
            // matters for bit-exact parity, which this mode does not claim, and dropping it lets
            // the compiler use the hardware reciprocal (+5% measured). -cl-fast-relaxed-math
            // goes further -- reassociation, native functions, finite-math assumptions -- for
            // +18% total on the same kernel. Density-function math stays finite (inputs are
            // block coordinates, constants come from datapacks), so the finite-math assumption
            // holds in practice.
            String options = "-DC2ME_REAL=float -cl-single-precision-constant "
                    + "-DC2ME_FAST_MATH -cl-mad-enable -cl-fast-relaxed-math";
            return System.getProperty("c2me.gpu.clBuildOptions", options);
        }
        // The verification mode: every operation correctly rounded and no contraction, so that
        // "0 blocks differ" means the kernel is right rather than lucky.
        return CLContext.DEFAULT_BUILD_OPTIONS;
    }

    private GpuPrecision() {
    }
}
