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
import com.ishland.c2me.opts.accel.gpu.common.GpuSurface;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Builds a chunk's surface from the device's decision.
 *
 * <p>Runs at the head of the surface step. When the device can decide the chunk its answer is
 * written and vanilla's walk is skipped; under verification vanilla runs as well and every
 * block is compared afterwards.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorSurface extends ChunkGenerator {

    private static final String BUILD_SURFACE = "buildSurface(Lnet/minecraft/server/level/WorldGenRegion;"
            + "Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/levelgen/RandomState;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)V";

    @Shadow @Final private Holder<NoiseGeneratorSettings> settings;

    private MixinNoiseBasedChunkGeneratorSurface(BiomeSource biomeSource) {
        super(biomeSource);
    }

    @Inject(method = BUILD_SURFACE, at = @At("HEAD"), cancellable = true)
    private void c2me$surfaceFromDevice(WorldGenRegion region, StructureManager structureManager,
                                        RandomState randomState, ChunkAccess chunk, CallbackInfo ci) {
        if (!Config.surface) return;
        if (SharedConstants.debugVoidTerrain(chunk.getPos())) return;
        if (GpuSurface.build(region, randomState, chunk, this.settings.value())) ci.cancel();
    }

    @Inject(method = BUILD_SURFACE, at = @At("RETURN"))
    private void c2me$compareSurface(WorldGenRegion region, StructureManager structureManager,
                                     RandomState randomState, ChunkAccess chunk, CallbackInfo ci) {
        if (GpuSurface.VERIFY) GpuSurface.verifyAfter(chunk);
    }
}
