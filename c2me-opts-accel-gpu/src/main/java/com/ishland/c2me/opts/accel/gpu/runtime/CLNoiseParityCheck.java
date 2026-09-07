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

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import java.util.List;

/**
 * Checks the OpenCL noise implementation against Minecraft's own, on the real device.
 *
 * <p>This is the gate for the whole GPU path. Worldgen parity is not a nice-to-have here: a
 * GPU result that differs from the CPU by even one ulp produces terrain that does not match
 * the rest of an existing world, which shows up as seams at the boundary between chunks
 * generated before and after the mod was installed. So the tolerance is exact equality on the
 * bit pattern, not an epsilon.
 *
 * <p>Run via {@code ./gradlew :c2me-opts-accel-gpu:checkNoiseParity}.
 */
public final class CLNoiseParityCheck {

    private CLNoiseParityCheck() {
    }

    /** Flattened GPU-side representation of one {@link PerlinNoise}. */
    public record PerlinData(byte[] permutations, double[] origins, double[] amplitudes,
                             byte[] octaveMask, int octaveCount,
                             double lowestFreqInputFactor, double lowestFreqValueFactor) {
    }

    /**
     * Extracts the state the kernel needs from a {@link PerlinNoise}.
     *
     * <p>Vanilla permits holes in the octave array (a null {@code ImprovedNoise}), which is why
     * the mask exists rather than assuming every octave is present.
     */
    public static PerlinData extract(PerlinNoise noise) {
        // Reflection rather than the c2me-base mixin accessors: this check runs as a plain
        // JavaExec, outside any mixin environment, so the accessor interfaces are not mixed in.
        // Keeping it standalone is the point -- it is a fast check that needs no game launch.
        ImprovedNoise[] levels = (ImprovedNoise[]) field(noise, "noiseLevels");
        DoubleList amplitudes = (DoubleList) field(noise, "amplitudes");

        int count = levels.length;
        byte[] perms = new byte[count * 256];
        double[] origins = new double[count * 3];
        double[] amps = new double[count];
        byte[] mask = new byte[count];

        for (int i = 0; i < count; i++) {
            ImprovedNoise level = levels[i];
            amps[i] = amplitudes.getDouble(i);
            if (level == null) {
                mask[i] = 0;
                continue;
            }
            mask[i] = 1;
            System.arraycopy((byte[]) field(level, "p"), 0, perms, i * 256, 256);
            // ImprovedNoise.xo/yo/zo are public in Mojmap, so no accessor is needed
            origins[i * 3] = level.xo;
            origins[i * 3 + 1] = level.yo;
            origins[i * 3 + 2] = level.zo;
        }
        return new PerlinData(perms, origins, amps, mask, count,
                (double) field(noise, "lowestFreqInputFactor"),
                (double) field(noise, "lowestFreqValueFactor"));
    }

    private static Object field(Object target, String name) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Cannot read " + name + " from " + target.getClass(), e);
            }
        }
        throw new IllegalStateException("No field " + name + " on " + target.getClass());
    }

    /**
     * Result of one comparison run.
     *
     * @param mismatches positions where the GPU and CPU results differ at all
     * @param maxUlpDiff largest observed difference, in ulps, for diagnosis
     */
    public record Result(int samples, int mismatches, long maxUlpDiff, double worstCpu,
                         double worstGpu, int[] worstPos) {

        public boolean exact() {
            return this.mismatches == 0;
        }

        @Override
        public String toString() {
            if (this.exact()) {
                return "PARITY OK: " + this.samples + " samples, bit-exact";
            }
            return String.format(
                    "PARITY FAILED: %d/%d samples differ, worst %d ulp at (%d,%d,%d) cpu=%s gpu=%s",
                    this.mismatches, this.samples, this.maxUlpDiff,
                    this.worstPos[0], this.worstPos[1], this.worstPos[2],
                    Double.toString(this.worstCpu), Double.toString(this.worstGpu));
        }
    }

    /** Compares two result arrays by bit pattern, reporting the worst divergence in ulps. */
    public static Result compare(double[] cpu, double[] gpu, List<int[]> positions) {
        StringBuilder samples = new StringBuilder();
        int shown = 0;
        int mismatches = 0;
        long maxUlp = 0;
        double worstCpu = 0, worstGpu = 0;
        int[] worstPos = new int[]{0, 0, 0};
        for (int i = 0; i < cpu.length; i++) {
            if (Double.doubleToLongBits(cpu[i]) == Double.doubleToLongBits(gpu[i])) {
                continue;
            }
            mismatches++;
            if (shown < 5) {
                int[] p = positions.get(i);
                samples.append(String.format("%n    (%d,%d,%d) cpu=%s gpu=%s",
                        p[0], p[1], p[2], cpu[i], gpu[i]));
                shown++;
            }
            long ulp = Math.abs(Double.doubleToLongBits(cpu[i]) - Double.doubleToLongBits(gpu[i]));
            if (ulp > maxUlp) {
                maxUlp = ulp;
                worstCpu = cpu[i];
                worstGpu = gpu[i];
                worstPos = positions.get(i);
            }
        }
        if (mismatches > 0) {
            System.out.println("  first mismatches:" + samples);
        }
        return new Result(cpu.length, mismatches, maxUlp, worstCpu, worstGpu, worstPos);
    }
}
