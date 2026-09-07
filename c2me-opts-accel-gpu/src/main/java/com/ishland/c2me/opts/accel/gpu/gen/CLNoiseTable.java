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

package com.ishland.c2me.opts.accel.gpu.gen;

import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.ImprovedNoiseAccess;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.NormalNoiseAccess;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.PerlinNoiseAccess;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import java.lang.reflect.Field;

/**
 * Flattens the {@link NormalNoise} instances a density graph references into buffers a kernel
 * can index.
 *
 * <p>Noise state is per-world-seed, so it cannot be baked into the generated source without
 * making every world produce a different kernel and defeating any shader cache. Instead the
 * source refers to noise by index and the state travels in buffers.
 *
 * <p>Identical noise instances are interned by identity: a vanilla router references the same
 * sampler from many nodes, and uploading it once per reference would waste both bandwidth and
 * device memory.
 */
public final class CLNoiseTable {

    /** Ints per noise entry in the descriptor buffer. */
    public static final int DESC_STRIDE = 11;

    /** Doubles per noise entry in the factor block. */
    private static final int FACTOR_STRIDE = 5;

    private final Object2IntOpenHashMap<NormalNoise> indices = new Object2IntOpenHashMap<>();
    private final ByteArrayList permutations = new ByteArrayList();
    private final ByteArrayList masks = new ByteArrayList();
    private final DoubleArrayList doubles = new DoubleArrayList();
    private final IntArrayList descriptors = new IntArrayList();

    public CLNoiseTable() {
        this.indices.defaultReturnValue(-1);
    }

    /** Interns a noise instance, returning the index the kernel uses to reach it. */
    public int intern(NormalNoise noise) {
        int existing = this.indices.getInt(noise);
        if (existing >= 0) return existing;
        int index = append(((NormalNoiseAccess) (Object) noise).c2me$first(),
                           ((NormalNoiseAccess) (Object) noise).c2me$second(),
                           ((NormalNoiseAccess) (Object) noise).c2me$valueFactor());
        this.indices.put(noise, index);
        return index;
    }

    /**
     * Interns the two halves directly.
     *
     * <p>Exists so the parity harness can build a table without constructing a NormalNoise,
     * whose codec initialises from the registries and would need a full game bootstrap.
     */
    public int append(PerlinNoise first, PerlinNoise second, double noiseValueFactor) {
        int index = this.descriptors.size() / DESC_STRIDE;

        int[] descFirst = appendPerlin(first);
        int[] descSecond = appendPerlin(second);

        int factorOffset = this.doubles.size();
        this.doubles.add(((PerlinNoiseAccess) (Object) first).c2me$lowestFreqInputFactor());
        this.doubles.add(((PerlinNoiseAccess) (Object) first).c2me$lowestFreqValueFactor());
        this.doubles.add(((PerlinNoiseAccess) (Object) second).c2me$lowestFreqInputFactor());
        this.doubles.add(((PerlinNoiseAccess) (Object) second).c2me$lowestFreqValueFactor());
        this.doubles.add(noiseValueFactor);

        for (int v : descFirst) this.descriptors.add(v);
        for (int v : descSecond) this.descriptors.add(v);
        this.descriptors.add(factorOffset);
        return index;
    }

    /**
     * @return {permOffset, originsOffset, amplitudesOffset, maskOffset, octaveCount}
     */
    private int[] appendPerlin(PerlinNoise noise) {
        ImprovedNoise[] levels = ((PerlinNoiseAccess) (Object) noise).c2me$noiseLevels();
        DoubleList amplitudes = ((PerlinNoiseAccess) (Object) noise).c2me$amplitudes();

        int permOffset = this.permutations.size();
        int maskOffset = this.masks.size();
        int originsOffset = this.doubles.size();

        // origins first (3 per octave), then amplitudes (1 per octave), so each block is
        // contiguous and the kernel can index them with a single stride
        for (ImprovedNoise level : levels) {
            if (level == null) {
                this.doubles.add(0.0);
                this.doubles.add(0.0);
                this.doubles.add(0.0);
            } else {
                this.doubles.add(level.xo);
                this.doubles.add(level.yo);
                this.doubles.add(level.zo);
            }
        }
        int amplitudesOffset = this.doubles.size();
        for (int i = 0; i < levels.length; i++) {
            this.doubles.add(amplitudes.getDouble(i));
        }

        for (ImprovedNoise level : levels) {
            // Vanilla allows a null octave; the mask is what lets the kernel skip it rather
            // than reading zeroed permutation data and producing a wrong contribution.
            this.masks.add((byte) (level == null ? 0 : 1));
            byte[] p = level == null ? new byte[256] : ((ImprovedNoiseAccess) (Object) level).c2me$p();
            for (byte b : p) this.permutations.add(b);
        }

        return new int[]{permOffset, originsOffset, amplitudesOffset, maskOffset, levels.length};
    }

    public byte[] permutations() {
        return this.permutations.toByteArray();
    }

    public byte[] masks() {
        return this.masks.toByteArray();
    }

    public double[] doubles() {
        return this.doubles.toDoubleArray();
    }

    public int[] descriptors() {
        return this.descriptors.toIntArray();
    }

    public int size() {
        return this.descriptors.size() / DESC_STRIDE;
    }

    /**
     * Reads a private field by name.
     *
     * <p>Reflection rather than the c2me-base mixin accessors so this is usable from the
     * standalone parity harness, which runs outside any mixin environment.
     */
    // The reflective field() helper that used to live here has been removed.
    //
    // It read Minecraft's noise internals by their Mojang names, which works in a development run
    // and cannot work anywhere else. reobf renames those fields; reflection by name does not
    // follow it. The failure was invisible until the kernel generator was handed a real world's
    // density graph on an SRG-named server, where it threw
    //
    //     IllegalStateException: No field first on class NormalNoise
    //
    // and the module reported "the device could not run the benchmark kernel" -- which reads like
    // a hardware problem and is not one. The fields are opened in c2me-base's access transformer
    // instead, so the accesses below are compiled and reobfuscated like any other field read.
}
