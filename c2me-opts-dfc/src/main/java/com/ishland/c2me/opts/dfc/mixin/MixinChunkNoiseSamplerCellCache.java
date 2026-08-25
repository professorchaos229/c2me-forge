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
import com.ishland.c2me.opts.dfc.common.gen.jvm.vif.NoisePosVanillaInterface;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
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

@Mixin(NoiseChunk.CacheAllInCell.class)
public abstract class MixinChunkNoiseSamplerCellCache implements IFastCacheLike {

    // The enclosing NoiseChunk. Upstream shadows the synthetic outer reference by its
    // intermediary name; the annotation processor cannot build a signature for a synthetic
    // this$0, so it is captured from the constructor instead -- the same value, supported route.
    @Unique
    private NoiseChunk c2me$outer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void c2me$captureOuter(NoiseChunk outer, DensityFunction filler, CallbackInfo ci) {
        this.c2me$outer = outer;
    }

    @Shadow
    @Final
    private double[] values;

    @Mutable
    @Shadow
    @Final
    private DensityFunction noiseFiller;

    @WrapMethod(method = "compute")
    private double wrapSample(DensityFunction.FunctionContext pos, Operation<Double> original) {
        if (pos instanceof NoiseChunk) {
            return original.call(pos);
        }
        if (pos instanceof NoisePosVanillaInterface vif && vif.getType() == EvalType.INTERPOLATION) {
            boolean interpolating = ((IChunkNoiseSampler) this.c2me$outer).getIsInInterpolationLoop();
            if (!interpolating) {
                return original.call(pos);
            }
            int cellStartBlockX = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockX();
            int cellStartBlockY = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockY();
            int cellStartBlockZ = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockZ();
            int cellWidth = ((IChunkNoiseSampler) this.c2me$outer).getHorizontalCellBlockCount();
            int cellHeight = ((IChunkNoiseSampler) this.c2me$outer).getVerticalCellBlockCount();
            int inCellX = pos.blockX() - cellStartBlockX;
            int inCellY = pos.blockY() - cellStartBlockY;
            int inCellZ = pos.blockZ() - cellStartBlockZ;
            return inCellX >= 0
                    && inCellY >= 0
                    && inCellZ >= 0
                    && inCellX < cellWidth
                    && inCellY < cellHeight
                    && inCellZ < cellWidth
                    ? this.values[((cellHeight - 1 - inCellY) * cellWidth + inCellX) * cellWidth + inCellZ]
                    : this.noiseFiller.compute(pos);
        }
        return original.call(pos);
    }

    @Override
    public double c2me$getCached(int x, int y, int z, EvalType evalType) {
        if (evalType == EvalType.INTERPOLATION) {
            boolean interpolating = ((IChunkNoiseSampler) this.c2me$outer).getIsInInterpolationLoop();
            if (interpolating) {
                int cellStartBlockX = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockX();
                int cellStartBlockY = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockY();
                int cellStartBlockZ = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockZ();
                int cellWidth = ((IChunkNoiseSampler) this.c2me$outer).getHorizontalCellBlockCount();
                int cellHeight = ((IChunkNoiseSampler) this.c2me$outer).getVerticalCellBlockCount();
                int inCellX = x - cellStartBlockX;
                int inCellY = y - cellStartBlockY;
                int inCellZ = z - cellStartBlockZ;
                if (inCellX >= 0 &&
                        inCellY >= 0 &&
                        inCellZ >= 0 &&
                        inCellX < cellWidth &&
                        inCellY < cellHeight &&
                        inCellZ < cellWidth) {
                    return this.values[((cellHeight - 1 - inCellY) * cellWidth + inCellX)
                            * cellWidth
                            + inCellZ];
                }
            }
        }

        return Double.longBitsToDouble(CACHE_MISS_NAN_BITS);
    }

    @Override
    public boolean c2me$getCached(double[] res, int[] x, int[] y, int[] z, EvalType evalType) {
        if (evalType == EvalType.INTERPOLATION) {
            boolean interpolating = ((IChunkNoiseSampler) this.c2me$outer).getIsInInterpolationLoop();
            if (interpolating) {
                int cellStartBlockX = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockX();
                int cellStartBlockY = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockY();
                int cellStartBlockZ = ((IChunkNoiseSampler) this.c2me$outer).getStartBlockZ();
                int cellWidth = ((IChunkNoiseSampler) this.c2me$outer).getHorizontalCellBlockCount();
                int cellHeight = ((IChunkNoiseSampler) this.c2me$outer).getVerticalCellBlockCount();
                for (int i = 0; i < res.length; i++) {
                    int inCellX = x[i] - cellStartBlockX;
                    int inCellY = y[i] - cellStartBlockY;
                    int inCellZ = z[i] - cellStartBlockZ;
                    if (inCellX >= 0 &&
                            inCellY >= 0 &&
                            inCellZ >= 0 &&
                            inCellX < cellWidth &&
                            inCellY < cellHeight &&
                            inCellZ < cellWidth) {
                        res[i] = this.values[((cellHeight - 1 - inCellY) * cellWidth + inCellX) * cellWidth + inCellZ];
                    } else {
                        System.out.println("partial cell values hit");
                        return false; // partial hit possible
                    }
                }
            }
        }

        return false;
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
        return "cache_all_in_cell";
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
