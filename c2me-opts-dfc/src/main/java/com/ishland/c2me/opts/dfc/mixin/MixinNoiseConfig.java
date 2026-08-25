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

import com.google.common.base.Stopwatch;
import com.ishland.c2me.opts.dfc.common.ast.opto.OptoPasses;
import com.ishland.c2me.opts.dfc.common.ducks.NoiseRouterExtension;
import com.ishland.c2me.opts.dfc.common.gen.jvm.BytecodeGen;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import net.minecraft.core.HolderGetter;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RandomState.class, priority = 900)
public class MixinNoiseConfig {

    @Mutable
    @Shadow @Final private NoiseRouter router;

    @Mutable
    @Shadow @Final private Climate.Sampler sampler;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void postCreate(NoiseGeneratorSettings chunkGeneratorSettings, HolderGetter<NormalNoise.NoiseParameters> noiseParametersLookup, long seed, CallbackInfo ci) {
        Stopwatch stopwatch = Stopwatch.createStarted();
        Reference2ReferenceMap<DensityFunction, OptoPasses.AstPair> optoCache = new Reference2ReferenceOpenHashMap<>();
        Reference2ReferenceMap<DensityFunction, DensityFunction> tempCache = new Reference2ReferenceOpenHashMap<>();
        DensityFunction finalFinalDensity = DensityFunctions.add(this.router.finalDensity(), DensityFunctions.BeardifierMarker.INSTANCE);
        NoiseRouter original = this.router;
        ((NoiseRouterExtension) (Object) original).c2me$setFinalFinalDensity(finalFinalDensity);
        BytecodeGen.Context genContext = BytecodeGen.initContext();
        this.router = new NoiseRouter(
                genContext.compileDelayed("barrier", this.router.barrierNoise()),
                genContext.compileDelayed("fluid_level_floodedness", this.router.fluidLevelFloodednessNoise()),
                genContext.compileDelayed("fluid_level_spread", this.router.fluidLevelSpreadNoise()),
                genContext.compileDelayed("lava", this.router.lavaNoise()),
                genContext.compileDelayed("temperature", this.router.temperature()),
                genContext.compileDelayed("vegetation", this.router.vegetation()),
                genContext.compileDelayed("continents", this.router.continents()),
                genContext.compileDelayed("erosion", this.router.erosion()),
                genContext.compileDelayed("depth", this.router.depth()),
                genContext.compileDelayed("ridges", this.router.ridges()),
                genContext.compileDelayed("initial_density_without_jaggedness", this.router.initialDensityWithoutJaggedness()),
                genContext.compileDelayed("final_density", this.router.finalDensity()),
                genContext.compileDelayed("vein_toggle", this.router.veinToggle()),
                genContext.compileDelayed("vein_ridged", this.router.veinRidged()),
                genContext.compileDelayed("vein_gap", this.router.veinGap())
        );
        ((NoiseRouterExtension) (Object) this.router).c2me$setFinalFinalDensity(
                genContext.compileDelayed("final_final_density", finalFinalDensity)
        );
        ((NoiseRouterExtension) (Object) this.router).c2me$setOriginalNoiseRouter(original);
        this.sampler = new Climate.Sampler(
                genContext.compileDelayed("multiNoiseSampler_temperature", this.sampler.temperature()),
                genContext.compileDelayed("multiNoiseSampler_vegetation", this.sampler.humidity()),
                genContext.compileDelayed("multiNoiseSampler_continents", this.sampler.continentalness()),
                genContext.compileDelayed("multiNoiseSampler_erosion", this.sampler.erosion()),
                genContext.compileDelayed("multiNoiseSampler_depth", this.sampler.depth()),
                genContext.compileDelayed("multiNoiseSampler_ridges", this.sampler.weirdness()),
                this.sampler.spawnTarget()
        );
        BytecodeGen.finalizeCompilation(genContext);
        stopwatch.stop();
        System.out.println(String.format("Density function compilation finished in %s", stopwatch));
    }

}
