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

import com.ishland.c2me.opts.accel.gpu.gen.CLGenContext;
import com.ishland.c2me.opts.accel.gpu.gen.CLKernelGen;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import org.lwjgl.opencl.CL10;

import java.util.List;

/**
 * Checks evaluating part of a graph at a substituted position, which is what {@code flat_cache}
 * requires.
 *
 * <p>A {@code flat_cache} does not cache: it samples once per 4x4 column, at the quart-aligned
 * corner with y forced to zero, and gives that value to every block in the column. Emitting it
 * as a pass-through would sample at the exact position instead -- a difference far too small to
 * notice in a screenshot and far too large to allow, since the CPU and GPU would then disagree
 * about where the ground is.
 *
 * <p>The graph is emitted twice into one kernel, once at the sampled position and once at the
 * quart-aligned one, and the two are added. That shape is deliberate. Both copies contain the
 * same sub-expressions, so if common-subexpression elimination were allowed to see through the
 * substitution it would reuse the outer variables inside and the second term would silently
 * become a copy of the first. Summing them means such a slip changes the answer instead of
 * hiding in it.
 */
public final class FlatCacheParityCheck {

    private FlatCacheParityCheck() {
    }

    public static CLNoiseParityCheck.Result run(CLDevices.DeviceInfo device, List<int[]> positions) {
        AstNode graph = GeneratedKernelCheck.buildGraph();

        CLGenContext ctx = new CLGenContext();
        // Threshold 2 outlines every node with a child, which is the point: this check evaluates
        // one graph at two different positions, so it is the one place that proves an outlined
        // function computes at the position it is *called* with rather than the one it was
        // generated under. At the production threshold this graph is too small to outline at all
        // and the mechanism would go untested until a modded world exercised it.
        ctx.planOutlining(graph, 2);
        String atPosition = CLKernelGen.emit(graph, ctx);

        String qx = ctx.nextVar("fcx");
        String qz = ctx.nextVar("fcz");
        ctx.append("int " + qx + " = c2me_x & ~3;");
        ctx.append("int " + qz + " = c2me_z & ~3;");
        ctx.pushCoordinates(qx, "0", qz);
        String atQuart = CLKernelGen.emit(graph, ctx);
        ctx.popCoordinates();

        String sum = ctx.declare("sum", atPosition + " + " + atQuart);
        String generated = ctx.assemble("c2me_generated", sum);

        int n = positions.size();
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            int[] p = positions.get(i);
            xs[i] = p[0];
            ys[i] = p[1];
            zs[i] = p[2];
            // Java's (v >> 2) << 2, which is what QuartPos round-tripping amounts to, and which
            // the kernel writes as v & ~3. Negative coordinates are the interesting half: both
            // must floor, not truncate.
            cpu[i] = GeneratedKernelCheck.evaluate(p[0], p[1], p[2])
                    + GeneratedKernelCheck.evaluate((p[0] >> 2) << 2, 0, (p[2] >> 2) << 2);
        }

        double[] gpu;
        try (CLContext cl = new CLContext(device)) {
            cl.buildProgram(CLContext.loadSource("/c2me/gpu/noise.cl")
                            + System.lineSeparator() + generated
                            + System.lineSeparator()
                            + CLContext.loadSource("/c2me/gpu/generated_test.cl"),
                    CLContext.DEFAULT_BUILD_OPTIONS);

            long kernel = cl.createKernel("c2me_test_generated");
            long out = cl.createOutputBuffer(n);
            int a = 0;
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(xs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ys));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(zs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.noiseTable().descriptors()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.noiseTable().permutations()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.noiseTable().masks()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.noiseTable().doubles()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.blendedTable().descriptors()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.blendedTable().permutations()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.blendedTable().masks()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.blendedTable().doubles()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.simplexPermutations()));
            CL10.clSetKernelArg1p(kernel, a, out);
            cl.run(kernel, n);
            gpu = cl.readDoubles(out, n);
        }
        return CLNoiseParityCheck.compare(cpu, gpu, positions);
    }
}
