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

package com.ishland.c2me.opts.dfc.mixin;

import com.ishland.c2me.base.mixin.access.IChunkNoiseSampler;
import com.ishland.c2me.opts.dfc.common.ast.EvalType;
import com.ishland.c2me.opts.dfc.common.ducks.IFastCacheLike;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NoiseChunk.FlatCache.class)
public abstract class MixinChunkNoiseSamplerFlatCache implements IFastCacheLike {

    // The enclosing NoiseChunk. Upstream shadows the synthetic outer reference by its
    // intermediary name; the annotation processor cannot build a signature for a synthetic
    // this$0, so it is captured from the constructor instead -- the same value, supported route.
    @Unique
    private NoiseChunk c2me$outer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void c2me$captureOuter(NoiseChunk outer, DensityFunction filler, boolean compute, CallbackInfo ci) {
        this.c2me$outer = outer;
    }

    @Shadow @Final private double[][] values;

    @Mutable
    @Shadow @Final private DensityFunction noiseFiller;

    @Override
    public double c2me$getCached(int x, int y, int z, EvalType evalType) {
        int i = QuartPos.fromBlock(x);
        int j = QuartPos.fromBlock(z);
        int k = i - ((IChunkNoiseSampler) this.c2me$outer).getStartBiomeX();
        int l = j - ((IChunkNoiseSampler) this.c2me$outer).getStartBiomeZ();
        int m = this.values.length;
        if (k >= 0 && l >= 0 && k < m && l < m) {
            return this.values[k][l];
        } else {
            return Double.longBitsToDouble(CACHE_MISS_NAN_BITS);
        }
    }

    @Override
    public boolean c2me$getCached(double[] res, int[] x, int[] y, int[] z, EvalType evalType) {
        for (int i = 0; i < res.length; i ++) {
            int i1 = QuartPos.fromBlock(x[i]);
            int j1 = QuartPos.fromBlock(z[i]);
            int k = i1 - ((IChunkNoiseSampler) this.c2me$outer).getStartBiomeX();
            int l = j1 - ((IChunkNoiseSampler) this.c2me$outer).getStartBiomeZ();
            int m = this.values.length;
            if (k >= 0 && l >= 0 && k < m && l < m) {
                res[i] = this.values[k][l];
            } else {
                System.out.println("partial flat values hit");
                return false; // partial hit possible
            }
        }
        return true;
    }

    @Override
    public void c2me$cache(int x, int y, int z, EvalType evalType, double cached) {
        // nop
    }

    @Override
    public void c2me$cache(double[] res, int[] x, int[] y, int[] z, EvalType evalType) {
        // nop
    }

    @Override
    public boolean c2me$isActualCache() {
        return true;
    }

    @Override
    public String c2me$describeCacheLike() {
        return "flat_cache";
    }

    @Override
    public DensityFunction c2me$getDelegate() {
        return this.noiseFiller;
    }

    @Override
    public DensityFunction c2me$withDelegate(DensityFunction noiseFiller) {
        this.noiseFiller = noiseFiller;
        return this;
    }
}
