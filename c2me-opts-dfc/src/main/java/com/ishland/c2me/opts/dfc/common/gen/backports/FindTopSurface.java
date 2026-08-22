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

import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;

public record FindTopSurface(DensityFunction delegate, DensityFunction upperBound, int lowerBound, int cellHeight) implements DensityFunction {

    @Override
    public double compute(final DensityFunction.FunctionContext pos) {
        int topY = Mth.floor(this.upperBound.compute(pos) / this.cellHeight) * this.cellHeight;
        if (topY <= this.lowerBound) {
            return this.lowerBound;
        } else {
            for (int blockY = topY; blockY >= this.lowerBound; blockY -= this.cellHeight) {
                if (this.delegate.compute(new DensityFunction.SinglePointContext(pos.blockX(), blockY, pos.blockZ())) > 0.0) {
                    return blockY;
                }
            }

            return this.lowerBound;
        }
    }

    @Override
    public void fillArray(final double[] densities, final DensityFunction.ContextProvider applier) {
        applier.fillAllDirectly(densities, this);
    }

    @Override
    public DensityFunction mapAll(final DensityFunction.Visitor visitor) {
        return visitor.apply(new FindTopSurface(this.delegate.mapAll(visitor), this.upperBound.mapAll(visitor), this.lowerBound, this.cellHeight));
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
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        throw new UnsupportedOperationException();
    }

}