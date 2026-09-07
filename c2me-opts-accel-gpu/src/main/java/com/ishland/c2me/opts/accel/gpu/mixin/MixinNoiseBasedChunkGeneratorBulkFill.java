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

import com.ishland.c2me.opts.accel.gpu.common.BulkFill;
import com.ishland.c2me.opts.accel.gpu.common.Config;
import com.ishland.c2me.opts.accel.gpu.common.GpuFill;
import com.ishland.c2me.opts.accel.gpu.common.ducks.IGpuFilledNoiseChunk;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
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
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces the noise step's per-block fill loop with one bulk write when the device has decided
 * the whole chunk.
 *
 * <p>Runs at the head of {@code doFill}: the NoiseChunk is created the way vanilla creates it,
 * the fill is prepared through it, and if the chunk qualifies its sections are written from the
 * result and the loop never starts. Otherwise nothing has been touched and the loop runs as
 * before -- reading the same result block by block, since preparing it is idempotent.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorBulkFill {

    @Shadow @Final private Holder<NoiseGeneratorSettings> settings;

    @Shadow
    protected abstract NoiseChunk createNoiseChunk(ChunkAccess chunk, StructureManager structureManager,
                                                   Blender blender, RandomState randomState);

    @Inject(method = "doFill", at = @At("HEAD"), cancellable = true)
    private void c2me$bulkFill(Blender blender, StructureManager structureManager,
                               RandomState randomState, ChunkAccess chunk, int minCellY,
                               int cellCountY, CallbackInfoReturnable<ChunkAccess> cir) {
        if (!Config.bulkWrite || GpuFill.VERIFY) return;
        if (SharedConstants.debugVoidTerrain(chunk.getPos())) return;
        final NoiseChunk noiseChunk = chunk.getOrCreateNoiseChunk(
                c -> this.createNoiseChunk(c, structureManager, blender, randomState));
        if (!(noiseChunk instanceof IGpuFilledNoiseChunk filled)) return;
        final GpuFill.Result fill = filled.c2me$prepareGpuFill();
        if (fill == null) return;
        final NoiseGeneratorSettings generatorSettings = this.settings.value();
        final int cellHeight = generatorSettings.noiseSettings().getCellHeight();
        if (!BulkFill.write(chunk, fill, generatorSettings.defaultBlock(), minCellY, cellCountY,
                cellHeight, filled.c2me$cellWidth())) {
            return;
        }
        filled.c2me$releaseGpuFill();
        cir.setReturnValue(chunk);
    }
}
