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
import com.ishland.c2me.opts.dfc.common.ducks.ICoordinatesFilling;
import com.ishland.c2me.opts.dfc.common.ducks.IDfcObjectCacheCapable;
import com.ishland.c2me.opts.dfc.common.gen.jvm.util.DfcObjectCache;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The anonymous {@link net.minecraft.world.level.levelgen.DensityFunction.ContextProvider} that
 * {@code NoiseChunk} uses for slice filling.
 *
 * <p>Upstream reaches the enclosing NoiseChunk by shadowing the synthetic outer reference
 * (as the intermediary name {@code field_36595}). That is not portable here: the Mixin
 * annotation processor crashes building a signature for a synthetic {@code this$0} field. The
 * enclosing instance is captured from the constructor instead, which is the same value by a
 * supported route.
 */
@Mixin(targets = "net/minecraft/world/level/levelgen/NoiseChunk$1")
public class MixinChunkNoiseSampler1 implements IDfcObjectCacheCapable, ICoordinatesFilling {

    @Unique
    private NoiseChunk c2me$outer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void c2me$captureOuter(NoiseChunk outer, CallbackInfo ci) {
        this.c2me$outer = outer;
    }

    @Override
    public DfcObjectCache c2me$getDfcObjectCache() {
        return ((IDfcObjectCacheCapable) this.c2me$outer).c2me$getDfcObjectCache();
    }

    @Override
    public void c2me$fillCoordinates(int[] x, int[] y, int[] z) {
        IChunkNoiseSampler sampler = (IChunkNoiseSampler) this.c2me$outer;
        for (int i = 0; i < sampler.getVerticalCellCount() + 1; i++) {
            x[i] = sampler.getStartBlockX() + sampler.getCellBlockX();
            y[i] = (i + sampler.getMinimumCellY()) * sampler.getVerticalCellBlockCount();
            z[i] = sampler.getStartBlockZ() + sampler.getCellBlockZ();
        }
    }
}
