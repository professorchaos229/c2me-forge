/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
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

package com.ishland.c2me.opts.dfc.mixin.equality;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Arrays;

@Mixin(PerlinNoise.class)
public class MixinOctavePerlinNoiseSampler {

    @Shadow @Final private ImprovedNoise[] noiseLevels;

    @Shadow @Final private DoubleList amplitudes;

    @Shadow @Final private double lowestFreqValueFactor;

    @Shadow @Final private double lowestFreqInputFactor;

    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (object == null || getClass() != object.getClass()) return false;
        MixinOctavePerlinNoiseSampler that = (MixinOctavePerlinNoiseSampler) object;
        return Double.compare(lowestFreqValueFactor, that.lowestFreqValueFactor) == 0 && Double.compare(lowestFreqInputFactor, that.lowestFreqInputFactor) == 0 && Arrays.equals(noiseLevels, that.noiseLevels) && Arrays.equals(amplitudes.toDoubleArray(), that.amplitudes.toDoubleArray());
    }

    @Override
    public int hashCode() {
        int result = 1;
        result = 31 * result + Arrays.hashCode(noiseLevels);
        result = 31 * result + Arrays.hashCode(amplitudes.toDoubleArray());
        result = 31 * result + Double.hashCode(lowestFreqValueFactor);
        result = 31 * result + Double.hashCode(lowestFreqInputFactor);
        return result;
    }
}
