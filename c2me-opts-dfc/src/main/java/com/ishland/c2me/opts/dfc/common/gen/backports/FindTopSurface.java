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

package com.ishland.c2me.opts.dfc.common.gen.backports;

import net.minecraft.util.dynamic.CodecHolder;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.gen.densityfunction.DensityFunction;

public record FindTopSurface(DensityFunction delegate, DensityFunction upperBound, int lowerBound, int cellHeight) implements DensityFunction {

    @Override
    public double sample(final DensityFunction.NoisePos pos) {
        int topY = MathHelper.floor(this.upperBound.sample(pos) / this.cellHeight) * this.cellHeight;
        if (topY <= this.lowerBound) {
            return this.lowerBound;
        } else {
            for (int blockY = topY; blockY >= this.lowerBound; blockY -= this.cellHeight) {
                if (this.delegate.sample(new DensityFunction.UnblendedNoisePos(pos.blockX(), blockY, pos.blockZ())) > 0.0) {
                    return blockY;
                }
            }

            return this.lowerBound;
        }
    }

    @Override
    public void fill(final double[] densities, final DensityFunction.EachApplier applier) {
        applier.fill(densities, this);
    }

    @Override
    public DensityFunction apply(final DensityFunction.DensityFunctionVisitor visitor) {
        return visitor.apply(new FindTopSurface(this.delegate.apply(visitor), this.upperBound.apply(visitor), this.lowerBound, this.cellHeight));
    }

    @Override
    public double minValue() {
        return this.lowerBound;
    }

    @Override
    public double maxValue() {
        return Math.max(this.lowerBound, this.upperBound.maxValue());
    }

    @Override
    public CodecHolder<? extends DensityFunction> getCodecHolder() {
        throw new UnsupportedOperationException();
    }

}