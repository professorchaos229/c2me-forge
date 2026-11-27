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
import com.ishland.c2me.opts.accel.gpu.common.GpuBiomes;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fills a chunk's biomes from the device's decision.
 *
 * <p>Runs at the head of {@code doCreateBiomes}. When the device can decide the chunk, its
 * answers go into the chunk through vanilla's own fill loop, behind a resolver that reads
 * them, and the CPU never samples the climate. Under verification vanilla runs as well and
 * every quart is compared afterwards.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorBiomes extends ChunkGenerator {

    @Shadow @Final private Holder<NoiseGeneratorSettings> settings;

    @Shadow
    protected abstract NoiseChunk createNoiseChunk(ChunkAccess chunk, StructureManager structureManager,
                                                   Blender blender, RandomState randomState);

    private MixinNoiseBasedChunkGeneratorBiomes(BiomeSource biomeSource) {
        super(biomeSource);
    }

    @Inject(method = "doCreateBiomes", at = @At("HEAD"), cancellable = true)
    private void c2me$biomesFromDevice(Blender blender, RandomState randomState,
                                       StructureManager structureManager, ChunkAccess chunk,
                                       CallbackInfo ci) {
        // Discard any pending verification from a failed previous generation on this thread.
        c2me$pending.remove();
        if (!Config.biomes) return;
        if (blender != Blender.empty() || chunk.getBelowZeroRetrogen() != null) return;
        if (this.biomeSource.getClass() != MultiNoiseBiomeSource.class) return;
        MultiNoiseBiomeSource source = (MultiNoiseBiomeSource) this.biomeSource;
        BiomeResolver resolver = GpuBiomes.resolverFor(randomState, source, chunk);
        if (resolver == null) return;
        if (GpuBiomes.VERIFY) {
            // Vanilla decides the chunk; the device's answers are compared afterwards.
            c2me$verifyAfter(chunk, resolver);
            return;
        }
        chunk.fillBiomesFromNoise(resolver, null);
        ci.cancel();
    }

    /**
     * Compares the device's biomes with what vanilla wrote, once vanilla has run.
     *
     * <p>Kept simple: the comparison is queued on the chunk by re-reading it right after the
     * original method returns, which the RETURN injection below does.
     */
    private static final ThreadLocal<BiomeResolver> c2me$pending = new ThreadLocal<>();

    private static void c2me$verifyAfter(ChunkAccess chunk, BiomeResolver resolver) {
        c2me$pending.set(resolver);
    }

    @Inject(method = "doCreateBiomes", at = @At("RETURN"))
    private void c2me$compareBiomes(Blender blender, RandomState randomState,
                                    StructureManager structureManager, ChunkAccess chunk,
                                    CallbackInfo ci) {
        BiomeResolver resolver = c2me$pending.get();
        if (resolver == null) return;
        c2me$pending.remove();
        int minQuartX = QuartPos.fromBlock(chunk.getPos().getMinBlockX());
        int minQuartZ = QuartPos.fromBlock(chunk.getPos().getMinBlockZ());
        int minQuartY = QuartPos.fromBlock(chunk.getMinBuildHeight());
        int rows = chunk.getHeight() >> 2;
        for (int qy = 0; qy < rows; qy++) {
            // Read through the section: the chunk's own getNoiseBiome refuses until the status
            // says the step is done, and this runs inside the step.
            net.minecraft.world.level.chunk.LevelChunkSection section =
                    chunk.getSection(chunk.getSectionIndexFromSectionY((minQuartY + qy) >> 2));
            for (int qx = 0; qx < 4; qx++) {
                for (int qz = 0; qz < 4; qz++) {
                    Holder<Biome> cpu = section.getNoiseBiome(qx, (minQuartY + qy) & 3, qz);
                    Holder<Biome> device = resolver.getNoiseBiome(minQuartX + qx, minQuartY + qy, minQuartZ + qz, null);
                    GpuBiomes.recordVerification(device, cpu, minQuartX + qx, minQuartY + qy, minQuartZ + qz);
                }
            }
        }
    }
}
