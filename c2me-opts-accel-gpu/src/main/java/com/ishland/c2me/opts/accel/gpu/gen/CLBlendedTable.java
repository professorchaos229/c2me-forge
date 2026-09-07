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
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.BlendedNoiseAccess;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.ImprovedNoiseAccess;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.PerlinNoiseAccess;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/**
 * Flattens {@link BlendedNoise} instances for the kernel.
 *
 * <p>Separate from {@link CLNoiseTable} because BlendedNoise uses its three PerlinNoise
 * instances quite differently from NormalNoise: it samples octaves directly and ignores their
 * amplitudes and lowest-frequency factors entirely, so only permutations and origins are
 * needed, plus five scalars of its own.
 */
public final class CLBlendedTable {

    /** Ints per entry: three {perm, origins, mask, octaves} blocks, then the factor offset. */
    public static final int DESC_STRIDE = 13;

    private final Object2IntOpenHashMap<BlendedNoise> indices = new Object2IntOpenHashMap<>();
    private final ByteArrayList permutations = new ByteArrayList();
    private final ByteArrayList masks = new ByteArrayList();
    private final DoubleArrayList doubles = new DoubleArrayList();
    private final IntArrayList descriptors = new IntArrayList();

    public CLBlendedTable() {
        this.indices.defaultReturnValue(-1);
    }

    public int intern(BlendedNoise noise) {
        int existing = this.indices.getInt(noise);
        if (existing >= 0) return existing;

        int index = this.descriptors.size() / DESC_STRIDE;
        this.indices.put(noise, index);

        BlendedNoiseAccess access = (BlendedNoiseAccess) (Object) noise;
        append(access.c2me$minLimitNoise(),
               access.c2me$maxLimitNoise(),
               access.c2me$mainNoise(),
               access.c2me$xzMultiplier(),
               access.c2me$yMultiplier(),
               access.c2me$xzFactor(),
               access.c2me$yFactor(),
               access.c2me$smearScaleMultiplier());
        return index;
    }

    /**
     * Appends an entry from the three PerlinNoise halves and the five scalars directly.
     *
     * <p>Lets the standalone harness build a table without ever loading BlendedNoise, whose
     * static initialiser reaches the registries and cannot run outside the game.
     */
    public int append(PerlinNoise minLimit, PerlinNoise maxLimit, PerlinNoise main,
                      double xzMultiplier, double yMultiplier, double xzFactor,
                      double yFactor, double smearScaleMultiplier) {
        int index = this.descriptors.size() / DESC_STRIDE;
        int[] min = appendPerlin(minLimit);
        int[] max = appendPerlin(maxLimit);
        int[] mainDesc = appendPerlin(main);

        int factorOffset = this.doubles.size();
        this.doubles.add(xzMultiplier);
        this.doubles.add(yMultiplier);
        this.doubles.add(xzFactor);
        this.doubles.add(yFactor);
        this.doubles.add(smearScaleMultiplier);

        for (int v : min) this.descriptors.add(v);
        for (int v : max) this.descriptors.add(v);
        for (int v : mainDesc) this.descriptors.add(v);
        this.descriptors.add(factorOffset);
        return index;
    }

    /** @return {permOffset, originsOffset, maskOffset, octaveCount} */
    private int[] appendPerlin(PerlinNoise noise) {
        ImprovedNoise[] levels = ((PerlinNoiseAccess) (Object) noise).c2me$noiseLevels();
        int permOffset = this.permutations.size();
        int maskOffset = this.masks.size();
        int originsOffset = this.doubles.size();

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
        for (ImprovedNoise level : levels) {
            this.masks.add((byte) (level == null ? 0 : 1));
            byte[] p = level == null ? new byte[256] : ((ImprovedNoiseAccess) (Object) level).c2me$p();
            for (byte b : p) this.permutations.add(b);
        }
        return new int[]{permOffset, originsOffset, maskOffset, levels.length};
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
}
