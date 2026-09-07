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
import com.ishland.c2me.opts.dfc.common.ast.binary.AddNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MaxNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MinNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MulNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.CoordinateNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.RangeChoiceNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.YClampedGradientNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.AbsNode;
import com.ishland.c2me.opts.dfc.common.ast.spline.SplineNormalNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.SqueezeNode;
import org.lwjgl.opencl.CL10;

import java.util.List;

/**
 * End-to-end check of the code generator: builds an AST, generates a kernel from it, runs it,
 * and compares against the same expression evaluated in Java.
 *
 * <p>The arithmetic emitters are individually simple, but the pieces that are easy to get
 * wrong are compositional -- shared-subexpression reuse, the branch structure of range choice
 * and short-circuiting min/max, and operator precedence in the emitted source. Those only show
 * up when a whole graph is generated and run.
 */
public final class GeneratedKernelCheck {

    private GeneratedKernelCheck() {
    }

    /**
     * A test graph plus the Java evaluation of the same expression.
     *
     * <p>Deliberately reuses sub-nodes ({@code base} appears three times) so the
     * common-subexpression path is exercised, and mixes in a range choice and a squeeze so the
     * branch and clamp emitters are covered.
     */
    public static AstNode buildGraph() {
        AstNode x = CoordinateNode.AXIS_X;
        AstNode y = CoordinateNode.AXIS_Y;
        AstNode z = CoordinateNode.AXIS_Z;

        AstNode base = new AddNode(new MulNode(x, new ConstantNode(0.013)),
                new MulNode(z, new ConstantNode(-0.007)));
        AstNode squeezed = new SqueezeNode(base);
        AstNode gradient = new YClampedGradientNode(-64.0, 320.0, -1.0, 1.0);
        AstNode mixed = new AddNode(squeezed, new MulNode(gradient, new ConstantNode(0.5)));
        AstNode clamped = new MaxNode(new ConstantNode(-2.0),
                new MinNode(new ConstantNode(2.0), mixed));
        AstNode choice = new RangeChoiceNode(base, -0.5, 0.5,
                new AbsNode(clamped),
                new MulNode(clamped, new ConstantNode(-1.0)));

        // A spline over the same coordinate. Non-zero derivatives at both ends so the linear
        // extension path is taken outside the range, and a zero derivative in the middle so the
        // short-circuit in linearExtend is covered too.
        AstNode spline = new SplineNormalNode(
                base,
                SPLINE_LOCATIONS,
                new AstNode[]{
                        new ConstantNode(-0.75),
                        new MulNode(y, new ConstantNode(0.002)),
                        new ConstantNode(0.4),
                        new AddNode(squeezed, new ConstantNode(0.1)),
                },
                SPLINE_DERIVATIVES);

        return new AddNode(new AddNode(choice, spline), new MulNode(base, new ConstantNode(2.0)));
    }

    static final float[] SPLINE_LOCATIONS = {-1.0f, -0.2f, 0.35f, 1.0f};
    static final float[] SPLINE_DERIVATIVES = {0.15f, 0.0f, -0.4f, 0.25f};

    /** CubicSpline.Multipoint.apply, in Java, for the graph above. Float throughout. */
    private static float spline(float coord, float[] values) {
        float[] loc = SPLINE_LOCATIONS;
        float[] der = SPLINE_DERIVATIVES;
        int last = loc.length - 1;
        // findIntervalStart: index of the last location <= coord, or -1
        int i = -1;
        for (int k = 0; k < loc.length; k++) {
            if (coord < loc[k]) break;
            i = k;
        }
        if (i < 0) {
            return der[0] == 0.0f ? values[0] : values[0] + der[0] * (coord - loc[0]);
        }
        if (i == last) {
            return der[last] == 0.0f ? values[last]
                    : values[last] + der[last] * (coord - loc[last]);
        }
        float t = (coord - loc[i]) / (loc[i + 1] - loc[i]);
        float v0 = values[i];
        float v1 = values[i + 1];
        float span = loc[i + 1] - loc[i];
        float a = der[i] * span - (v1 - v0);
        float b = -der[i + 1] * span + (v1 - v0);
        float lerpV = v0 + t * (v1 - v0);
        float lerpD = a + t * (b - a);
        return lerpV + t * (1.0f - t) * lerpD;
    }

    /** The same expression, in Java. Kept deliberately literal so it is easy to check by eye. */
    public static double evaluate(int px, int py, int pz) {
        double base = px * 0.013 + pz * -0.007;
        double c = Math.max(-1.0, Math.min(1.0, base));
        double squeezed = c / 2.0 - c * c * c / 24.0;
        double t = Math.max(0.0, Math.min(1.0, (py - -64.0) / (320.0 - -64.0)));
        double gradient = -1.0 + t * (1.0 - -1.0);
        double mixed = squeezed + gradient * 0.5;
        double clamped = Math.max(-2.0, Math.min(2.0, mixed));
        double choice = (base >= -0.5 && base < 0.5) ? Math.abs(clamped) : clamped * -1.0;

        float[] splineValues = {
                (float) -0.75,
                (float) (py * 0.002),
                (float) 0.4,
                (float) (squeezed + 0.1),
        };
        double splineResult = spline((float) base, splineValues);

        return (choice + splineResult) + base * 2.0;
    }

    public static CLNoiseParityCheck.Result run(CLDevices.DeviceInfo device, List<int[]> positions) {
        AstNode graph = buildGraph();
        CLGenContext ctx = new CLGenContext();
        String generated = CLKernelGen.generate(ctx, graph, "c2me_generated");

        if (Boolean.getBoolean("c2me.gpu.dumpSource")) {
            System.out.println("--- generated ---");
            System.out.println(generated);
        }

        int n = positions.size();
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            int[] p = positions.get(i);
            xs[i] = p[0];
            ys[i] = p[1];
            zs[i] = p[2];
            cpu[i] = evaluate(p[0], p[1], p[2]);
        }

        double[] gpu = runGenerated(device, ctx, generated, xs, ys, zs);
        return CLNoiseParityCheck.compare(cpu, gpu, positions);
    }

    /**
     * Builds and runs a generated {@code c2me_generated} over the given positions.
     *
     * <p>Shared with the other generator checks, which differ only in what source they hand it
     * and what they compare the answers against.
     */
    static double[] runGenerated(CLDevices.DeviceInfo device, CLGenContext ctx, String generated,
                                 int[] xs, int[] ys, int[] zs) {
        int n = xs.length;
        try (CLContext cl = new CLContext(device)) {
            String source = CLContext.loadSource("/c2me/gpu/noise.cl")
                    + System.lineSeparator() + generated
                    + System.lineSeparator() + CLContext.loadSource("/c2me/gpu/generated_test.cl");
            cl.buildProgram(source, CLContext.DEFAULT_BUILD_OPTIONS);

            long kernel = cl.createKernel("c2me_test_generated");
            long out = cl.createOutputBuffer(n);
            com.ishland.c2me.opts.accel.gpu.gen.CLNoiseTable table = ctx.noiseTable();
            int a = 0;
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(xs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ys));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(zs));
            // Empty buffers are legal here: this graph references no noise, and the kernel
            // signature is fixed regardless.
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.descriptors()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.permutations()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.masks()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.doubles()));
            com.ishland.c2me.opts.accel.gpu.gen.CLBlendedTable blend = ctx.blendedTable();
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blend.descriptors()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blend.permutations()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blend.masks()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blend.doubles()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ctx.simplexPermutations()));
            CL10.clSetKernelArg1p(kernel, a, out);
            cl.run(kernel, n);
            return cl.readDoubles(out, n);
        }
    }
}
