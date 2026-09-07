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

import com.ishland.c2me.opts.accel.gpu.common.GpuFill;
import com.ishland.c2me.opts.accel.gpu.common.GpuVerification;
import com.ishland.c2me.opts.accel.gpu.common.InterpolatorGrids;
import com.ishland.c2me.opts.accel.gpu.common.ducks.IGpuFilledNoiseChunk;
import com.ishland.c2me.opts.accel.gpu.mixin.access.INoiseBasedAquiferAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;

/**
 * Routes the noise step's work through the GPU where the device has it.
 *
 * <p>Two things happen at the head of {@code initializeForFirstCellX}, before vanilla asks
 * for anything a column at a time: the chunk's interpolator corner grids are computed on the
 * device, and, when the whole chunk qualifies, so is every block's state. Each per-column
 * {@code fillArray} inside {@code fillSlice} then copies out of the grids or is left to run
 * untouched, and each {@code getInterpolatedState} reads the block out of the fill result or
 * is left to compute it. Everything the device did not do falls through to the original call,
 * so the CPU path stays the definition of correct and the GPU path is only ever an alternative
 * route to the same numbers.
 */
@Mixin(NoiseChunk.class)
public abstract class MixinNoiseChunk implements IGpuFilledNoiseChunk {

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
    @Shadow private int cellStartBlockY;
    @Shadow private int inCellX;
    @Shadow private int inCellY;
    @Shadow private int inCellZ;
    @Shadow private long interpolationCounter;
    @Shadow private long arrayInterpolationCounter;
    @Shadow private boolean fillingCell;

    @Shadow public abstract Blender getBlender();
    @Shadow public abstract Aquifer aquifer();
    @Shadow public abstract int blockX();
    @Shadow public abstract int blockY();
    @Shadow public abstract int blockZ();

    @Unique
    private InterpolatorGrids c2me$gpuGrids;

    @Unique
    private GpuFill.Result c2me$gpuFill;

    /** Whether the device has been asked about this chunk; it is asked once. */
    @Unique
    private boolean c2me$gpuPrepared;

    /** What the fill decided for the block being verified, or -1 outside verification. */
    @Unique
    private int c2me$verifyCode = -1;

    // The dimension's random state and generator settings, which the constructor receives and
    // vanilla does not keep; the block fill is keyed on the first and shaped by the second.
    @Unique
    private RandomState c2me$randomState;
    @Unique
    private NoiseGeneratorSettings c2me$generatorSettings;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void c2me$captureSettings(int cellCountXZ, RandomState randomState, int minX,
                                      int minZ, NoiseSettings settings,
                                      DensityFunctions.BeardifierOrMarker beardifier,
                                      NoiseGeneratorSettings generatorSettings,
                                      Aquifer.FluidPicker fluidPicker, Blender blender,
                                      CallbackInfo ci) {
        this.c2me$randomState = randomState;
        this.c2me$generatorSettings = generatorSettings;
    }

    /**
     * Precomputes every interpolator's corner grid for the chunk, and then the blocks.
     *
     * <p>Blending is excluded rather than handled. When a chunk borders pre-1.18 terrain the
     * density functions consult the neighbouring chunks' heightmaps, which is per-chunk state
     * no kernel has; the density function compiler declines the same case for the same reason.
     */
    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void prepareGpuGrids(CallbackInfo ci) {
        this.c2me$prepareGpuFill();
    }

    /**
     * Once per NoiseChunk, whether reached from the bulk write path or from the start of
     * interpolation. The bulk path asks first and, when the chunk does not qualify, vanilla's
     * loop starts interpolation afterwards and must find the same result rather than a second
     * round of device work.
     */
    @Override
    public GpuFill.Result c2me$prepareGpuFill() {
        if (this.c2me$gpuPrepared) return this.c2me$gpuFill;
        this.c2me$gpuPrepared = true;
        if (this.getBlender() != Blender.empty()) return null;
        // The block fill computes the corner lattice itself, so it is tried first: when it
        // succeeds nothing needs the grids on this side of the bus, and the separate corner
        // program -- a second dispatch, a download, an upload, and a queue every worker
        // blocked on -- is not run at all.
        this.c2me$gpuFill = GpuFill.prepare((NoiseChunk) (Object) this, this.interpolators,
                this.wrapped, this.c2me$randomState, this.c2me$generatorSettings,
                this.cellWidth, this.cellHeight, this.cellCountXZ, this.cellCountY,
                this.cellNoiseMinY, this.firstCellX, this.firstCellZ);
        if (this.c2me$gpuFill != null && !GpuFill.VERIFY) return this.c2me$gpuFill;
        this.c2me$gpuGrids = InterpolatorGrids.prepare(this.interpolators, this.wrapped,
                this.firstCellX, this.firstCellZ, this.cellNoiseMinY,
                this.cellCountXZ, this.cellCountY, this.cellWidth, this.cellHeight);
        return this.c2me$gpuFill;
    }

    @Override
    public void c2me$releaseGpuFill() {
        this.c2me$gpuFill = null;
    }

    @Override
    public int c2me$cellWidth() {
        return this.cellWidth;
    }

    /** The fill result is a chunk's worth of bytes; it is not needed once the loop ends. */
    @Inject(method = "stopInterpolation", at = @At("HEAD"))
    private void c2me$releaseGpuFill(CallbackInfo ci) {
        this.c2me$gpuFill = null;
    }

    /**
     * Answers the block from the fill result.
     *
     * <p>Under verification this only remembers the answer and lets vanilla compute its own,
     * so that {@link #c2me$verifyBlockState} can compare the two; the world is then generated
     * by the CPU and the GPU is merely checked.
     */
    @Inject(method = "getInterpolatedState", at = @At("HEAD"), cancellable = true)
    private void c2me$blockStateFromGpu(CallbackInfoReturnable<BlockState> cir) {
        GpuFill.Result fill = this.c2me$gpuFill;
        if (fill == null) return;
        int code = fill.codeAt(this.blockX(), this.blockY(), this.blockZ());
        if (code < 0) {
            // Falling through here means vanilla is about to interpolate -- from slices this
            // chunk skipped filling, because the fill was supposed to cover every block of it.
            // The fill's y range is built from the same cellNoiseMinY and cellCountY the loop
            // iterates, so this is unreachable; it is checked rather than assumed because the
            // failure would be silent wrong terrain rather than a crash.
            GpuFill.reportUncoveredBlock(this.blockX(), this.blockY(), this.blockZ());
            return;
        }
        if (GpuFill.VERIFY) {
            this.c2me$verifyCode = code;
            return;
        }
        if (this.aquifer() instanceof INoiseBasedAquiferAccess aquifer) {
            aquifer.c2me$setShouldScheduleFluidUpdate((code & GpuFill.UPDATE_BIT) != 0);
        }
        cir.setReturnValue(fill.state(code));
    }

    @Inject(method = "getInterpolatedState", at = @At("RETURN"))
    private void c2me$verifyBlockState(CallbackInfoReturnable<BlockState> cir) {
        if (!GpuFill.VERIFY) return;
        int code = this.c2me$verifyCode;
        if (code < 0) return;
        this.c2me$verifyCode = -1;
        GpuFill.verify(this.c2me$gpuFill, code, cir.getReturnValue(),
                this.aquifer().shouldScheduleFluidUpdate(),
                this.blockX(), this.blockY(), this.blockZ());
    }

    /*
     * The four methods below are the interpolation loop, and once the device has decided every
     * block of the chunk they are pure duplication: the block state rule that would have read
     * an interpolated value is bypassed, and so is the aquifer behind it. updateForZ alone runs
     * once per block -- 180,224 times a chunk, nine lerps each -- and selectCellYZ fills the
     * cell cache with the very final-density values the kernel just produced.
     *
     * Each one is cancelled at the head and its field writes reproduced, rather than wrapped
     * around the loop, because c2me-opts-dfc @Overwrites three of them to iterate an array and
     * there is no longer a call to intercept. Reproducing the assignments is the price: they are
     * what makes blockX/blockY/blockZ answer, and this mixin looks the block up in the fill
     * result by exactly those coordinates.
     */

    @Unique
    private boolean c2me$interpolationIsDeadWeight() {
        return this.c2me$gpuFill != null && !GpuFill.VERIFY;
    }

    @Inject(method = "selectCellYZ", at = @At("HEAD"), cancellable = true)
    private void c2me$skipSelectCellYZ(int cellY, int cellZ, CallbackInfo ci) {
        if (!c2me$interpolationIsDeadWeight()) return;
        this.cellStartBlockY = (cellY + this.cellNoiseMinY) * this.cellHeight;
        this.cellStartBlockZ = (this.firstCellZ + cellZ) * this.cellWidth;
        // Both increments, so anything counting cache generations still sees the same sequence.
        this.arrayInterpolationCounter += 2;
        this.fillingCell = false;
        ci.cancel();
    }

    @Inject(method = "updateForY", at = @At("HEAD"), cancellable = true)
    private void c2me$skipUpdateForY(int blockY, double delta, CallbackInfo ci) {
        if (!c2me$interpolationIsDeadWeight()) return;
        this.inCellY = blockY - this.cellStartBlockY;
        ci.cancel();
    }

    @Inject(method = "updateForX", at = @At("HEAD"), cancellable = true)
    private void c2me$skipUpdateForX(int blockX, double delta, CallbackInfo ci) {
        if (!c2me$interpolationIsDeadWeight()) return;
        this.inCellX = blockX - this.cellStartBlockX;
        ci.cancel();
    }

    @Inject(method = "updateForZ", at = @At("HEAD"), cancellable = true)
    private void c2me$skipUpdateForZ(int blockZ, double delta, CallbackInfo ci) {
        if (!c2me$interpolationIsDeadWeight()) return;
        this.inCellZ = blockZ - this.cellStartBlockZ;
        this.interpolationCounter++;
        ci.cancel();
    }

    @WrapOperation(
            method = "fillSlice",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseChunk$NoiseInterpolator;"
                            + "fillArray([DLnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V"))
    private void fillColumnFromGpu(NoiseChunk.NoiseInterpolator interpolator, double[] target,
                                   DensityFunction.ContextProvider provider,
                                   Operation<Void> original) {
        if (this.c2me$gpuFill != null && !GpuFill.VERIFY) {
            // Every block of this chunk is already decided, so the values this column would
            // hold are read by nothing. Filling it would be the CPU redoing the interpolation
            // the device has done.
            return;
        }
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
