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

import com.ishland.c2me.opts.accel.gpu.common.Config;
import com.ishland.c2me.opts.accel.gpu.common.GpuColumns;
import net.minecraft.core.Holder;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.OptionalInt;
import java.util.function.Predicate;

/**
 * Answers {@code iterateNoiseColumn} height queries from the device.
 *
 * <p>Only the {@code getBaseHeight} form -- a predicate and no column to fill -- is taken;
 * {@code getBaseColumn} wants every block of the column and keeps the CPU walk. Under
 * verification the device's answer is kept aside, the walk runs, and the two are compared at
 * the return.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorColumns {

    @Shadow @Final private Holder<NoiseGeneratorSettings> settings;

    /** The device's answer while the CPU walk runs for comparison; null outside verification. */
    @Unique
    private static final ThreadLocal<Integer> c2me$deviceAnswer = new ThreadLocal<>();

    @Inject(method = "iterateNoiseColumn", at = @At("HEAD"), cancellable = true)
    private void c2me$heightFromDevice(LevelHeightAccessor level, RandomState randomState,
                                       int x, int z, MutableObject<NoiseColumn> column,
                                       Predicate<BlockState> predicate,
                                       CallbackInfoReturnable<OptionalInt> cir) {
        if (!Config.deviceColumns || column != null || predicate == null) return;
        int id = GpuColumns.predicateId(predicate);
        if (id < 0) return;
        Integer answer = GpuColumns.query(randomState, this.settings.value(), level, x, z, id);
        if (answer == null) return;
        if (GpuColumns.VERIFY) {
            c2me$deviceAnswer.set(answer);
            return;
        }
        cir.setReturnValue(answer == GpuColumns.NONE ? OptionalInt.empty() : OptionalInt.of(answer + 1));
    }

    @Inject(method = "iterateNoiseColumn", at = @At("RETURN"))
    private void c2me$verifyHeight(LevelHeightAccessor level, RandomState randomState,
                                   int x, int z, MutableObject<NoiseColumn> column,
                                   Predicate<BlockState> predicate,
                                   CallbackInfoReturnable<OptionalInt> cir) {
        if (!GpuColumns.VERIFY) return;
        Integer answer = c2me$deviceAnswer.get();
        if (answer == null) return;
        c2me$deviceAnswer.remove();
        GpuColumns.recordVerification(x, z, GpuColumns.predicateId(predicate), answer, cir.getReturnValue());
    }
}
