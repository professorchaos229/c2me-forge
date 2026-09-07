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

import org.lwjgl.opencl.CL10;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

/**
 * Times a dumped kernel against synthetic noise state, to say WHERE it is slow.
 *
 * <p>{@code ./gradlew :c2me-opts-accel-gpu:timeKernel -Pkernel=<file.cl> [-Ptables=zero|random]}
 *
 * <p>The one experiment this exists for: run the identical instruction stream twice, once with
 * zeroed permutation tables and once with random ones. Zero tables make every lane's table
 * lookup land on the same cache line, which is the memory system's best case; random tables
 * scatter the lookups, which is what real noise does. The instruction count, register pressure
 * and code size are identical in both runs -- only memory locality differs -- so the timing gap
 * between them is the table-lookup latency, measured rather than argued about. If zero tables
 * barely help, the kernel is bound by something the memory system cannot explain: occupancy,
 * instruction-cache misses, or arithmetic throughput.
 *
 * <p>The table CONTENTS are made up (results are garbage and nothing checks them), but their
 * SHAPE is faithful: octave counts, offsets and masks follow the descriptor layout in noise.cl,
 * so every loop runs a realistic number of times. Timing with zero octave counts would measure
 * a kernel that skips all its work, which is the mistake this class is careful not to make.
 */
public final class KernelTimeMain {

    private KernelTimeMain() {
    }

    /** Noise entries synthesized; must cover every index the generated source baked in. */
    private static final int NOISES = Integer.getInteger("c2me.timing.noises", 64);

    /** Octaves per perlin. Amarena's samplers are mostly 2-6, a few larger. */
    private static final int OCTAVES = Integer.getInteger("c2me.timing.octaves", 4);

    private static final int[] SIZES = {2_560, 16_384, 65_536, 262_144};

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: KernelTimeMain <kernel.cl> [zero|random]");
            System.exit(2);
            return;
        }
        String source = Files.readString(Path.of(args[0]), StandardCharsets.UTF_8);
        boolean randomTables = args.length > 1 && args[1].startsWith("random");

        CLDevices.DeviceInfo device = CLDevices.select();
        if (device == null) {
            System.err.println("No usable OpenCL device.");
            System.exit(2);
            return;
        }
        System.out.println("Device: " + device);
        System.out.printf("Tables: %s, %d noises x %d octaves, options: %s%n",
                randomTables ? "random (realistic scatter)" : "zero (cache-perfect)",
                NOISES, OCTAVES, CLContext.DEFAULT_BUILD_OPTIONS);

        Random rng = new Random(0x5EEDL);

        // --- noise state, per the descriptor layout in noise.cl -----------------------------
        int maxOct = 16;
        int[] noiseDesc = new int[NOISES * 11];
        // doubles: [0..4] factors, [8..8+3*maxOct) origins, then amplitudes
        int originsOff = 8;
        int amplitudesOff = originsOff + 3 * maxOct;
        double[] noiseDoubles = new double[amplitudesOff + maxOct];
        noiseDoubles[0] = 0.005; noiseDoubles[1] = 0.7;   // inputFactorA, valueFactorA
        noiseDoubles[2] = 0.005; noiseDoubles[3] = 0.7;   // inputFactorB, valueFactorB
        noiseDoubles[4] = 0.6;                            // valueFactor
        for (int i = 0; i < maxOct; i++) {
            noiseDoubles[originsOff + i * 3] = 11.3 + i;
            noiseDoubles[originsOff + i * 3 + 1] = 42.7 + i;
            noiseDoubles[originsOff + i * 3 + 2] = 7.9 + i;
            noiseDoubles[amplitudesOff + i] = 1.0;
        }
        for (int n = 0; n < NOISES; n++) {
            int b = n * 11;
            for (int half = 0; half < 2; half++) {
                noiseDesc[b + half * 5] = 0;                  // permOffset (shared tables)
                noiseDesc[b + half * 5 + 1] = originsOff;
                noiseDesc[b + half * 5 + 2] = amplitudesOff;
                noiseDesc[b + half * 5 + 3] = 0;              // maskOffset
                noiseDesc[b + half * 5 + 4] = OCTAVES;
            }
            noiseDesc[b + 10] = 0;                            // factorOffset
        }
        byte[] perms = new byte[maxOct * 256];
        if (randomTables) rng.nextBytes(perms);
        byte[] masks = new byte[maxOct];
        java.util.Arrays.fill(masks, (byte) 1);

        // --- blended noise: sub-descriptors {perm, origins, mask, count} at +0,+4,+8 --------
        int[] blendDesc = new int[13];
        for (int s = 0; s < 3; s++) {
            blendDesc[s * 4] = 0;
            blendDesc[s * 4 + 1] = originsOff;
            blendDesc[s * 4 + 2] = 0;
            blendDesc[s * 4 + 3] = s == 2 ? 8 : 16;           // main octaves 8, limit 16
        }
        blendDesc[12] = 0;
        double[] blendDoubles = new double[originsOff + 3 * maxOct];
        blendDoubles[0] = 171.103; blendDoubles[1] = 342.206; // xz/y multiplier
        blendDoubles[2] = 80.0; blendDoubles[3] = 160.0;      // xz/y factor
        blendDoubles[4] = 8.0;                                // smear
        for (int i = 0; i < maxOct; i++) {
            blendDoubles[originsOff + i * 3] = 3.1 + i;
            blendDoubles[originsOff + i * 3 + 1] = 9.4 + i;
            blendDoubles[originsOff + i * 3 + 2] = 1.7 + i;
        }
        byte[] blendPerms = new byte[maxOct * 256];
        if (randomTables) rng.nextBytes(blendPerms);
        byte[] blendMasks = new byte[maxOct];
        java.util.Arrays.fill(blendMasks, (byte) 1);
        int[] simplexPerm = new int[512];

        int max = SIZES[SIZES.length - 1];
        int[] xs = new int[max], ys = new int[max], zs = new int[max];
        for (int i = 0; i < max; i++) {
            xs[i] = rng.nextInt(2_000_000) - 1_000_000;
            ys[i] = rng.nextInt(384) - 64;
            zs[i] = rng.nextInt(2_000_000) - 1_000_000;
        }

        try (CLContext cl = new CLContext(device)) {
            long start = System.nanoTime();
            cl.buildProgram(source, CLContext.DEFAULT_BUILD_OPTIONS);
            System.out.printf("built in %.1f s%n", (System.nanoTime() - start) / 1e9);

            long kernel = cl.createKernel("c2me_evaluate_batch");

            // The multi-graph batch kernel leads with a position count and fans each position
            // out to every graph; older dumps have neither. Detected from the source so one
            // tool reads both vintages.
            boolean multi = source.contains("const int positions");
            int graphs = 1;
            if (multi) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("case (\\d+): return c2me_root_").matcher(source);
                while (m.find()) graphs = Math.max(graphs, Integer.parseInt(m.group(1)) + 1);
                System.out.printf("multi-graph kernel: %d graphs per position%n", graphs);
            }

            long out = cl.createOutputBuffer(max * graphs);
            int a = 0;
            if (multi) CL10.clSetKernelArg1i(kernel, a++, 0);  // set per size below
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(xs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ys));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(zs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(noiseDesc));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(perms));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(masks));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(noiseDoubles));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blendDesc));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blendPerms));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blendMasks));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(blendDoubles));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(simplexPerm));
            CL10.clSetKernelArg1p(kernel, a, out);

            for (int size : SIZES) {
                if (multi) CL10.clSetKernelArg1i(kernel, 0, size);
                int global = size * graphs;
                for (int i = 0; i < 3; i++) cl.run(kernel, global);   // warmup
                int reps = size >= 262_144 ? 8 : 24;
                long t0 = System.nanoTime();
                for (int i = 0; i < reps; i++) cl.run(kernel, global);
                long elapsed = System.nanoTime() - t0;
                double perDispatchUs = elapsed / 1e3 / reps;
                System.out.printf("  %9d pos (%9d items): %8.2f M items/s  (%10.1f us/dispatch)%n",
                        size, global, (double) global * reps / (elapsed / 1e9) / 1e6, perDispatchUs);
            }

            // Sanity: the answers are garbage, but they must be finite garbage -- NaN poisons
            // timing comparability because some hardware takes flush paths on it.
            double[] check = cl.readDoubles(out, 8);
            System.out.print("  sample outputs:");
            for (double v : check) System.out.printf(" %.3g", v);
            System.out.println();
        }
    }
}
