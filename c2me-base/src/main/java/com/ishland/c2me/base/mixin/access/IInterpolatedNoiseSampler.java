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

package com.ishland.c2me.base.mixin.access;

import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BlendedNoise.class)
public interface IInterpolatedNoiseSampler {

    @Accessor("minLimitNoise")
    PerlinNoise getLowerInterpolatedNoise();

    @Accessor("maxLimitNoise")
    PerlinNoise getUpperInterpolatedNoise();

    @Accessor("mainNoise")
    PerlinNoise getInterpolationNoise();

    @Accessor("xzScale")
    double getScaledXzScale();

    @Accessor("yScale")
    double getScaledYScale();

    @Accessor("xzFactor")
    double getXzFactor();

    @Accessor("yFactor")
    double getYFactor();

    @Accessor("smearScaleMultiplier")
    double getSmearScaleMultiplier();

    @Accessor("maxValue")
    double getMaxValue();

    @Accessor("xzScale")
    double getXzScale();

    @Accessor("yScale")
    double getYScale();

}
