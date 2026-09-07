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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.compat.lithostitched;

import com.google.common.collect.MapMaker;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

/**
 * Wires a Lithostitched {@code sample_density} placement condition's density function once per
 * dimension instead of once per test.
 *
 * <p>The condition rebuilds its function on every call: {@code mapAll} with a fresh
 * {@code NoiseWiringHelper}, which walks the whole tree, resolves every noise against the
 * random state and memoises the walk in a {@code HashMap} keyed by density function -- so each
 * placement attempt pays a tree rebuild plus structural hashing of every noise sampler in it.
 * On a pack that puts the condition on its vegetation, that was 4.4% of all worldgen CPU, with
 * {@code PerlinNoise.hashCode} alone at 3%.
 *
 * <p>The wired function depends on the function itself and on what the helper reads from its
 * context: the seed, the legacy-random flag of the generator settings, and the random state.
 * The random state is created for exactly one seed and one settings holder, so it determines
 * the other two, and one wired function per (condition, random state) is the same function the
 * rebuild would produce. It is immutable once built and safe to evaluate from any thread.
 */
@Pseudo
@Mixin(targets = "dev.worldgen.lithostitched.worldgen.placementcondition.SampleDensityPlacementCondition", remap = false)
public abstract class MixinSampleDensityPlacementCondition {

    /**
     * Keyed by condition identity and then by random state; both weak, so a reloaded
     * datapack or a closed world lets its entries go.
     */
    @Unique
    private static final Map<Object, Map<RandomState, DensityFunction>> c2me$wired =
            new MapMaker().weakKeys().makeMap();

    @WrapOperation(
            method = "test",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/DensityFunction;mapAll(Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)Lnet/minecraft/world/level/levelgen/DensityFunction;",
                    remap = true),
            remap = false)
    private DensityFunction c2me$wireOnce(DensityFunction function, DensityFunction.Visitor visitor,
                                          Operation<DensityFunction> original) {
        if (!(visitor instanceof INoiseWiringHelperAccess helper)) {
            return original.call(function, visitor);
        }
        final RandomState randomState = helper.c2me$randomState();
        if (randomState == null) return original.call(function, visitor);
        final Map<RandomState, DensityFunction> byState = c2me$wired.computeIfAbsent(this,
                unused -> new MapMaker().weakKeys().makeMap());
        DensityFunction wired = byState.get(randomState);
        if (wired == null) {
            wired = original.call(function, visitor);
            byState.put(randomState, wired);
        }
        return wired;
    }
}
