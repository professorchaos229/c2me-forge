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

import java.util.List;

/**
 * Checks that splitting a graph into functions does not change what it computes.
 *
 * <p>Outlining exists to keep a modded graph's kernel small enough for a driver to compile, and
 * it works by cutting the graph at a size threshold. Where the cuts land is a tuning decision
 * with no bearing on the result, so the result must not move when they move -- that is the
 * property this asserts, by generating the same graph at several thresholds and comparing every
 * one against the same Java evaluation, bit for bit.
 *
 * <p>Threshold 2 is the interesting one: it outlines every node that has a child, so almost
 * nothing is left inlined and the machinery is exercised as hard as the graph allows. If a
 * mistake in scoping, ordering or position substitution can show up at all, it shows up there.
 *
 * <p>Runs without the game. The graph is {@link GeneratedKernelCheck}'s, which references no
 * noise, so it needs neither the mixin-applied noise accessors nor a bootstrapped registry --
 * the two things that stop the rest of the parity harness running standalone. That is what
 * makes this a check that can gate generator work in seconds instead of a world generation.
 */
public final class OutliningParityCheck {

    private OutliningParityCheck() {
    }

    /**
     * Thresholds to generate at. {@link Integer#MAX_VALUE} outlines nothing and is the control:
     * it reproduces the emission this backend used before outlining existed.
     */
    private static final int[] THRESHOLDS = {Integer.MAX_VALUE, 2, 3, 5, 8, 16};

    public record Result(boolean ok, String detail) {
        @Override
        public String toString() {
            return detail;
        }
    }

    public static Result run(CLDevices.DeviceInfo device, List<int[]> positions) {
        AstNode graph = GeneratedKernelCheck.buildGraph();

        int n = positions.size();
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            int[] p = positions.get(i);
            xs[i] = p[0];
            ys[i] = p[1];
            zs[i] = p[2];
            cpu[i] = GeneratedKernelCheck.evaluate(p[0], p[1], p[2]);
        }

        StringBuilder detail = new StringBuilder();
        boolean ok = true;
        for (int threshold : THRESHOLDS) {
            CLGenContext ctx = new CLGenContext();
            ctx.planOutlining(graph, threshold);
            String result = CLKernelGen.emit(graph, ctx);
            String generated = ctx.assemble("c2me_generated", result);

            double[] gpu = GeneratedKernelCheck.runGenerated(device, ctx, generated, xs, ys, zs);
            CLNoiseParityCheck.Result comparison = CLNoiseParityCheck.compare(cpu, gpu, positions);

            if (detail.length() > 0) detail.append("; ");
            detail.append(threshold == Integer.MAX_VALUE ? "off" : "t=" + threshold)
                    .append(": ").append(ctx.outlinedFunctionCount()).append(" fn, ")
                    .append(generated.length()).append(" chars, ")
                    .append(comparison.exact() ? "exact" : "MISMATCH " + comparison);
            ok &= comparison.exact();

            // Threshold 2 must actually have cut something, or the check passed by doing
            // nothing -- the failure mode where a test is green because it never ran.
            if (threshold == 2 && ctx.outlinedFunctionCount() == 0) {
                detail.append(" (NOTHING OUTLINED)");
                ok = false;
            }
        }
        return new Result(ok, detail.toString());
    }
}
