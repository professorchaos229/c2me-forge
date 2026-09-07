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

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.lwjgl.opencl.CL10;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Runs the OpenCL noise implementation against Minecraft's own and reports any divergence.
 *
 * <p>{@code ./gradlew :c2me-opts-accel-gpu:checkNoiseParity}
 *
 * <p>Exits non-zero on mismatch so it can gate a build. There is no tolerance: the comparison
 * is on the bit pattern, because "close enough" noise still produces terrain that does not
 * line up with chunks the CPU generated.
 */
public final class NoiseParityMain {

    private static final long SEED = 0x5EEDL;

    public static void main(String[] args) {
        // Full Bootstrap.bootStrap() drags in Forge's network registry and needs a real
        // mod-loading environment. BuiltInRegistries.bootStrap() is the lower-level entry point
        // and is enough for the codecs that density-function classes initialise statically.
        // Best-effort: the noise checks do not need it, so a failure here is not fatal.
        try {
            net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        } catch (Throwable t) {
            System.out.println("Registry bootstrap unavailable (" + t + "); "
                    + "checks needing registry-backed codecs will be skipped");
        }
        CLDevices.DeviceInfo device = CLDevices.select();
        if (device == null) {
            System.err.println("No usable OpenCL device; cannot check parity.");
            System.exit(2);
            return;
        }

        // PerlinNoise rather than NormalNoise: NormalNoise's codec is initialised from the
        // registries, which need a full bootstrap. PerlinNoise has no such dependency, and it
        // is where all the transcribed arithmetic lives -- NormalNoise merely sums two of these
        // and scales the result.
        RandomSource random = new LegacyRandomSource(SEED);
        PerlinNoise noise = PerlinNoise.create(random, -7,
                new DoubleArrayList(new double[]{1.0, 1.0, 1.0, 1.0, 1.0}));
        CLNoiseParityCheck.PerlinData data = CLNoiseParityCheck.extract(noise);

        List<int[]> positions = buildProbePositions();
        int n = positions.size();
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            int[] p = positions.get(i);
            xs[i] = p[0];
            ys[i] = p[1];
            zs[i] = p[2];
            cpu[i] = noise.getValue(p[0], p[1], p[2]);
        }

        double[] gpu;
        try (CLContext cl = new CLContext(device)) {
            String source = CLContext.loadSource("/c2me/gpu/noise.cl")
                    + "\n" + CLContext.loadSource("/c2me/gpu/parity_test.cl");
            cl.buildProgram(source, CLContext.DEFAULT_BUILD_OPTIONS);
            String log = cl.getBuildLog().trim();
            if (!log.isEmpty()) {
                System.out.println("Build log:\n" + log);
            }

            long kernel = cl.createKernel("c2me_test_perlin_noise");
            long out = cl.createOutputBuffer(n);

            int a = 0;
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(xs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ys));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(zs));
            a = bindPerlin(cl, kernel, a, data);
            CL10.clSetKernelArg1p(kernel, a, out);

            cl.run(kernel, n);
            gpu = cl.readDoubles(out, n);
        }

        CLNoiseParityCheck.Result direct = CLNoiseParityCheck.compare(cpu, gpu, positions);
        System.out.println("direct:  " + direct);

        CLNoiseParityCheck.Result indexed = checkIndexed(device, positions);
        System.out.println("indexed: " + indexed);

        CLNoiseParityCheck.Result blended = checkBlended(device, positions);
        System.out.println("blended: " + blended);

        measureScaling(device);

        CLNoiseParityCheck.Result batch = checkBatch(device, positions);
        System.out.println("batch:   " + batch);

        boolean codegenOk;
        try {
            CLNoiseParityCheck.Result generated = GeneratedKernelCheck.run(device, positions);
            System.out.println("codegen: " + generated);
            codegenOk = generated.exact();
        } catch (Throwable t) {
            // Do not let an environment problem masquerade as a parity pass.
            System.out.println("codegen: SKIPPED (" + t + ")");
            codegenOk = false;
        }

        boolean flatCacheOk;
        try {
            CLNoiseParityCheck.Result flat = FlatCacheParityCheck.run(device, positions);
            System.out.println("flatcache: " + flat);
            flatCacheOk = flat.exact();
        } catch (Throwable t) {
            System.out.println("flatcache: SKIPPED (" + t + ")");
            flatCacheOk = false;
        }

        boolean coalescerOk;
        try {
            String problem = BatchCoalescerCheck.run(device);
            System.out.println("coalesce: " + (problem == null ? "OK" : "FAILED: " + problem));
            coalescerOk = problem == null;
        } catch (Throwable t) {
            System.out.println("coalesce: SKIPPED (" + t + ")");
            coalescerOk = false;
        }

        System.exit(direct.exact() && indexed.exact() && blended.exact()
                && batch.exact() && codegenOk && flatCacheOk && coalescerOk ? 0 : 1);
    }

    /**
     * Finds where dispatch overhead stops dominating.
     *
     * <p>The per-dispatch cost is roughly constant, so the useful question is not "how fast is
     * the GPU" but "how many positions must a dispatch carry before the fixed cost stops being
     * most of it". That number decides whether worldgen can dispatch per chunk or has to batch
     * across many, which is an architectural decision rather than a tuning one.
     */
    private static void measureScaling(CLDevices.DeviceInfo device) {
        int max = 1 << 20;
        try (com.ishland.c2me.opts.accel.gpu.runtime.CLDensityProgram program =
                     com.ishland.c2me.opts.accel.gpu.runtime.CLDensityProgram.compile(
                             device, GeneratedKernelCheck.buildGraph(), max)) {
            if (program == null) return;
            int[] xs = new int[max], ys = new int[max], zs = new int[max];
            Random rng = new Random(99L);
            for (int i = 0; i < max; i++) {
                xs[i] = rng.nextInt(2_000_000) - 1_000_000;
                ys[i] = rng.nextInt(384) - 64;
                zs[i] = rng.nextInt(2_000_000) - 1_000_000;
            }
            double[] out = new double[max];
            System.out.println("  dispatch scaling:");
            for (int size : new int[]{1_024, 4_096, 16_384, 65_536, 262_144, 1_048_576}) {
                for (int i = 0; i < 4; i++) program.evaluate(xs, ys, zs, out, size);
                int reps = size >= 262_144 ? 16 : 64;
                long start = System.nanoTime();
                for (int i = 0; i < reps; i++) program.evaluate(xs, ys, zs, out, size);
                long elapsed = System.nanoTime() - start;
                double us = elapsed / (double) reps / 1000.0;
                System.out.printf("    %9d pos: %8.2f M pos/s  (%8.1f us/dispatch)%n",
                        size, (double) size * reps / (elapsed / 1e9) / 1e6, us);
            }
        } catch (Throwable t) {
            System.out.println("  dispatch scaling unavailable: " + t);
        }
    }

    /**
     * Checks the batching path end to end: CLDensityProgram compiles a graph, uploads its
     * buffers, and evaluates a batch through the same entry point worldgen will use.
     *
     * <p>Distinct from the codegen check, which builds and runs a kernel by hand. This one goes
     * through the real program object -- reusable position buffers, the batch kernel, the
     * readback -- so it covers the plumbing rather than the arithmetic.
     */
    private static CLNoiseParityCheck.Result checkBatch(CLDevices.DeviceInfo device,
                                                        List<int[]> positions) {
        int n = positions.size();
        try (com.ishland.c2me.opts.accel.gpu.runtime.CLDensityProgram program =
                     com.ishland.c2me.opts.accel.gpu.runtime.CLDensityProgram.compile(
                             device, GeneratedKernelCheck.buildGraph(), n)) {
            if (program == null) {
                System.out.println("  batch: graph reported unsupported");
                return new CLNoiseParityCheck.Result(n, n, 0, 0, 0, new int[]{0, 0, 0});
            }
            int[] xs = new int[n], ys = new int[n], zs = new int[n];
            double[] cpu = new double[n];
            for (int i = 0; i < n; i++) {
                int[] p = positions.get(i);
                xs[i] = p[0];
                ys[i] = p[1];
                zs[i] = p[2];
                cpu[i] = GeneratedKernelCheck.evaluate(p[0], p[1], p[2]);
            }
            double[] gpu = new double[n];
            program.evaluate(xs, ys, zs, gpu, n);
            CLNoiseParityCheck.Result result = CLNoiseParityCheck.compare(cpu, gpu, positions);

            // Throughput, not a benchmark against the real CPU path -- the reference here is a
            // hand-written expression, not the DFC-compiled function, so the two are not
            // comparable. This is a sanity figure: a dispatch rate in the single thousands
            // would mean the transfer is dominating and the batch size is wrong.
            for (int size : new int[]{1024, n}) {
                if (size > n) continue;
                for (int i = 0; i < 8; i++) program.evaluate(xs, ys, zs, gpu, size);
                int reps = 64;
                long start = System.nanoTime();
                for (int i = 0; i < reps; i++) program.evaluate(xs, ys, zs, gpu, size);
                long elapsed = System.nanoTime() - start;
                double perSecond = (double) size * reps / (elapsed / 1e9);
                System.out.printf("  throughput: %8.2f M pos/s at batch %6d (%.0f us/dispatch)%n",
                        perSecond / 1e6, size, elapsed / (double) reps / 1000.0);
            }

            return result;
        }
    }

    /**
     * Checks the BlendedNoise kernel.
     *
     * <p>The reference is built from vanilla's own PerlinNoise/ImprovedNoise primitives rather
     * than from BlendedNoise itself, whose static initialiser reaches the registries and cannot
     * run outside the game. So this verifies the OpenCL transcription -- reversed octave
     * indexing, the wrap calls, the five-argument noise, the saturation short-circuits -- but
     * the *structure* of the loops is transcribed from vanilla by hand at both ends. A
     * misreading of vanilla's algorithm would be reproduced in both and would not be caught
     * here; only an in-game comparison against real worldgen can close that gap.
     */
    private static CLNoiseParityCheck.Result checkBlended(CLDevices.DeviceInfo device,
                                                          List<int[]> positions) {
        double xzMultiplier = 0.25, yMultiplier = 0.125;
        double xzFactor = 80.0, yFactor = 160.0, smear = 8.0;

        RandomSource r = new LegacyRandomSource(0xB1E9DL);
        PerlinNoise minLimit = PerlinNoise.createLegacyForBlendedNoise(r, java.util.stream.IntStream.rangeClosed(-15, 0));
        PerlinNoise maxLimit = PerlinNoise.createLegacyForBlendedNoise(r, java.util.stream.IntStream.rangeClosed(-15, 0));
        PerlinNoise main = PerlinNoise.createLegacyForBlendedNoise(r, java.util.stream.IntStream.rangeClosed(-7, 0));

        com.ishland.c2me.opts.accel.gpu.gen.CLBlendedTable table =
                new com.ishland.c2me.opts.accel.gpu.gen.CLBlendedTable();
        table.append(minLimit, maxLimit, main, xzMultiplier, yMultiplier, xzFactor, yFactor, smear);

        int n = positions.size();
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            int[] p = positions.get(i);
            xs[i] = p[0];
            ys[i] = p[1];
            zs[i] = p[2];
            cpu[i] = blendedReference(minLimit, maxLimit, main,
                    xzMultiplier, yMultiplier, xzFactor, yFactor, smear, p[0], p[1], p[2]);
        }

        double[] gpu;
        try (CLContext cl = new CLContext(device)) {
            cl.buildProgram(CLContext.loadSource("/c2me/gpu/noise.cl")
                    + System.lineSeparator()
                    + CLContext.loadSource("/c2me/gpu/parity_test.cl"),
                    CLContext.DEFAULT_BUILD_OPTIONS);
            long kernel = cl.createKernel("c2me_test_blended_noise");
            long out = cl.createOutputBuffer(n);
            int a = 0;
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(xs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ys));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(zs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.descriptors()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.permutations()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.masks()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.doubles()));
            CL10.clSetKernelArg1p(kernel, a, out);
            cl.run(kernel, n);
            gpu = cl.readDoubles(out, n);
        }
        return CLNoiseParityCheck.compare(cpu, gpu, positions);
    }

    /** BlendedNoise.compute, transcribed, using vanilla's own noise primitives. */
    private static double blendedReference(PerlinNoise minLimit, PerlinNoise maxLimit,
                                           PerlinNoise main, double xzMultiplier,
                                           double yMultiplier, double xzFactor, double yFactor,
                                           double smear, int bx, int by, int bz) {
        double d0 = bx * xzMultiplier;
        double d1 = by * yMultiplier;
        double d2 = bz * xzMultiplier;
        double d3 = d0 / xzFactor;
        double d4 = d1 / yFactor;
        double d5 = d2 / xzFactor;
        double d6 = yMultiplier * smear;
        double d7 = d6 / yFactor;

        double d10 = 0.0;
        double scale = 1.0;
        for (int i = 0; i < 8; i++) {
            ImprovedNoise octave = main.getOctaveNoise(i);
            if (octave != null) {
                d10 += octave.noise(PerlinNoise.wrap(d3 * scale), PerlinNoise.wrap(d4 * scale),
                        PerlinNoise.wrap(d5 * scale), d7 * scale, d4 * scale) / scale;
            }
            scale /= 2.0;
        }

        double blend = (d10 / 10.0 + 1.0) / 2.0;
        boolean skipMin = blend >= 1.0;
        boolean skipMax = blend <= 0.0;

        double d8 = 0.0, d9 = 0.0;
        scale = 1.0;
        for (int j = 0; j < 16; j++) {
            double d12 = PerlinNoise.wrap(d0 * scale);
            double d13 = PerlinNoise.wrap(d1 * scale);
            double d14 = PerlinNoise.wrap(d2 * scale);
            double d15 = d6 * scale;
            if (!skipMin) {
                ImprovedNoise octave = minLimit.getOctaveNoise(j);
                if (octave != null) d8 += octave.noise(d12, d13, d14, d15, d1 * scale) / scale;
            }
            if (!skipMax) {
                ImprovedNoise octave = maxLimit.getOctaveNoise(j);
                if (octave != null) d9 += octave.noise(d12, d13, d14, d15, d1 * scale) / scale;
            }
            scale /= 2.0;
        }
        double a = d8 / 512.0, b = d9 / 512.0;
        double lerped = blend < 0.0 ? a : (blend > 1.0 ? b : a + blend * (b - a));
        return lerped / 128.0;
    }

    /**
     * Checks the indexed path with several distinct noise instances interned into one table,
     * so the descriptor offsets actually have to be right -- a single-entry table would pass
     * with every offset stuck at zero.
     */
    private static CLNoiseParityCheck.Result checkIndexed(CLDevices.DeviceInfo device,
                                                          List<int[]> positions) {
        int noiseCount = 4;
        com.ishland.c2me.opts.accel.gpu.gen.CLNoiseTable table =
                new com.ishland.c2me.opts.accel.gpu.gen.CLNoiseTable();
        PerlinNoise[] firsts = new PerlinNoise[noiseCount];
        PerlinNoise[] seconds = new PerlinNoise[noiseCount];
        double[] valueFactors = new double[noiseCount];

        for (int i = 0; i < noiseCount; i++) {
            RandomSource r = new LegacyRandomSource(SEED + i * 7717L);
            // vary the octave count so the offsets differ between entries
            double[] amps = new double[2 + i];
            java.util.Arrays.fill(amps, 1.0);
            firsts[i] = PerlinNoise.create(r, -7 - i, new DoubleArrayList(amps));
            seconds[i] = PerlinNoise.create(r, -7 - i, new DoubleArrayList(amps));
            valueFactors[i] = 0.5 + 0.25 * i;
            table.append(firsts[i], seconds[i], valueFactors[i]);
        }

        int n = positions.size();
        int[] xs = new int[n], ys = new int[n], zs = new int[n], idx = new int[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            int[] p = positions.get(i);
            xs[i] = p[0];
            ys[i] = p[1];
            zs[i] = p[2];
            int k = i % noiseCount;
            idx[i] = k;
            // NormalNoise.getValue, spelled out: the second half is sampled at INPUT_FACTOR
            double a = firsts[k].getValue(p[0], p[1], p[2]);
            double b = seconds[k].getValue(p[0] * 1.0181268882175227D,
                                           p[1] * 1.0181268882175227D,
                                           p[2] * 1.0181268882175227D);
            cpu[i] = (a + b) * valueFactors[k];
        }

        double[] gpu;
        try (CLContext cl = new CLContext(device)) {
            cl.buildProgram(CLContext.loadSource("/c2me/gpu/noise.cl")
                    + System.lineSeparator()
                    + CLContext.loadSource("/c2me/gpu/parity_test.cl"),
                    CLContext.DEFAULT_BUILD_OPTIONS);
            long kernel = cl.createKernel("c2me_test_indexed_noise");
            long out = cl.createOutputBuffer(n);
            int a = 0;
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(xs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(ys));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(zs));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(idx));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.descriptors()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.permutations()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.masks()));
            CL10.clSetKernelArg1p(kernel, a++, cl.createBuffer(table.doubles()));
            CL10.clSetKernelArg1p(kernel, a, out);
            cl.run(kernel, n);
            gpu = cl.readDoubles(out, n);
        }
        return CLNoiseParityCheck.compare(cpu, gpu, positions);
    }

    private static int bindPerlin(CLContext cl, long kernel, int arg,
                                  CLNoiseParityCheck.PerlinData d) {
        CL10.clSetKernelArg1p(kernel, arg++, cl.createBuffer(d.permutations()));
        CL10.clSetKernelArg1p(kernel, arg++, cl.createBuffer(d.origins()));
        CL10.clSetKernelArg1p(kernel, arg++, cl.createBuffer(d.amplitudes()));
        CL10.clSetKernelArg1p(kernel, arg++, cl.createBuffer(d.octaveMask()));
        CL10.clSetKernelArg1i(kernel, arg++, d.octaveCount());
        CL10.clSetKernelArg1d(kernel, arg++, d.lowestFreqInputFactor());
        CL10.clSetKernelArg1d(kernel, arg++, d.lowestFreqValueFactor());
        return arg;
    }

    /**
     * Probe positions, chosen to hit the cases where a transcription is most likely to be wrong
     * rather than to cover uniformly: negative coordinates (where Mth.floor and C's floor
     * disagree), lattice boundaries, extreme build heights, and coordinates far enough out to
     * exercise wrap().
     */
    private static List<int[]> buildProbePositions() {
        List<int[]> out = new ArrayList<>();
        for (int x = -3; x <= 3; x++) {
            for (int y = -3; y <= 3; y++) {
                for (int z = -3; z <= 3; z++) {
                    out.add(new int[]{x, y, z});
                }
            }
        }
        int[] interesting = {-64, -1, 0, 1, 63, 64, 255, 256, 320, -2048, 2048, 1_000_000, -1_000_000};
        for (int x : interesting) {
            for (int y : new int[]{-64, 0, 64, 320}) {
                for (int z : interesting) {
                    out.add(new int[]{x, y, z});
                }
            }
        }
        Random random = new Random(1234L);
        for (int i = 0; i < 4096; i++) {
            out.add(new int[]{
                    random.nextInt(4_000_000) - 2_000_000,
                    random.nextInt(384) - 64,
                    random.nextInt(4_000_000) - 2_000_000});
        }
        return out;
    }
}
