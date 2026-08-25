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

package com.ishland.c2me.opts.accel.gpu.mixin;

import com.ishland.c2me.opts.accel.gpu.common.GpuVerification;
import com.ishland.c2me.opts.accel.gpu.common.InterpolatorGrids;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;

/**
 * Fills the chunk's interpolator corner grids on the GPU, once, before vanilla asks for them a
 * column at a time.
 *
 * <p>Two injections and no behaviour of its own: the grid is computed at the head of
 * {@code initializeForFirstCellX}, and each per-column {@code fillArray} inside
 * {@code fillSlice} either copies out of it or is left to run untouched. Everything the copy
 * cannot serve -- a graph with no kernel, a device that failed, a position off the lattice --
 * falls through to the original call, so the CPU path stays the definition of correct and the
 * GPU path is only ever an alternative route to the same numbers.
 */
@Mixin(NoiseChunk.class)
public abstract class MixinNoiseChunk {

    @Shadow @Final private int cellWidth;
    @Shadow @Final private int cellHeight;
    @Shadow @Final private int cellCountXZ;
    @Shadow @Final private int cellCountY;
    @Shadow @Final private int cellNoiseMinY;
    @Shadow @Final private int firstCellX;
    @Shadow @Final private int firstCellZ;
    @Shadow @Final private List<NoiseChunk.NoiseInterpolator> interpolators;

    // Vanilla's marker-to-wrapper map, which is the only remaining route from an interpolator
    // back to the density function it was built around.
    @Shadow @Final private Map<DensityFunction, DensityFunction> wrapped;
    @Shadow private int cellStartBlockX;
    @Shadow private int cellStartBlockZ;

    @Shadow public abstract Blender getBlender();

    @Unique
    private InterpolatorGrids c2me$gpuGrids;

    /**
     * Precomputes every interpolator's corner grid for the chunk.
     *
     * <p>Blending is excluded rather than handled. When a chunk borders pre-1.18 terrain the
     * density functions consult the neighbouring chunks' heightmaps, which is per-chunk state
     * no kernel has; the density function compiler declines the same case for the same reason.
     */
    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void prepareGpuGrids(CallbackInfo ci) {
        if (this.getBlender() != Blender.empty()) return;
        this.c2me$gpuGrids = InterpolatorGrids.prepare(this.interpolators, this.wrapped,
                this.firstCellX, this.firstCellZ, this.cellNoiseMinY,
                this.cellCountXZ, this.cellCountY, this.cellWidth, this.cellHeight);
    }

    @WrapOperation(
            method = "fillSlice",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseChunk$NoiseInterpolator;"
                            + "fillArray([DLnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V"))
    private void fillColumnFromGpu(NoiseChunk.NoiseInterpolator interpolator, double[] target,
                                   DensityFunction.ContextProvider provider,
                                   Operation<Void> original) {
        InterpolatorGrids grids = this.c2me$gpuGrids;
        if (grids != null
                && grids.fillColumn(interpolator, target, this.cellStartBlockX, this.cellStartBlockZ)) {
            if (GpuVerification.ENABLED) {
                // Run the CPU path over the same column and compare. Bit-exactness is checked
                // against synthetic graphs on every build; this checks it against whatever the
                // datapacks in the world actually loaded, which is the claim that matters.
                double[] reference = new double[target.length];
                long began = System.nanoTime();
                original.call(interpolator, reference, provider);
                GpuVerification.recordCpu(System.nanoTime() - began, reference.length);
                GpuVerification.compare(target, reference,
                        this.cellStartBlockX, this.cellStartBlockZ);
            }
            return;
        }
        original.call(interpolator, target, provider);
    }
}
