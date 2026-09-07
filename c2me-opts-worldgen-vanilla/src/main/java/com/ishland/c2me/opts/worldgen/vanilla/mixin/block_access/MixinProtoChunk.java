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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.block_access;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reads a block out of a generating chunk without re-deriving the chunk's shape each time.
 *
 * <p>Vanilla's read asks the height accessor for the build limits and the section index on
 * every call, and the accessor is the level: each answer is two or three virtual calls ending
 * in a dimension-type record. The limits are fixed for the life of the chunk, so they are read
 * once when it is built. The section lookup is then a shift and a subtraction.
 */
@Mixin(ProtoChunk.class)
public abstract class MixinProtoChunk extends ChunkAccess {

    @Unique
    private static final BlockState c2me$AIR = Blocks.AIR.defaultBlockState();
    @Unique
    private static final BlockState c2me$VOID_AIR = Blocks.VOID_AIR.defaultBlockState();

    @Unique
    private int c2me$minY;
    @Unique
    private int c2me$maxY;
    @Unique
    private int c2me$minSection;

    private MixinProtoChunk() {
        super(null, null, null, null, 0L, null, null);
    }

    @Inject(method = "<init>(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/chunk/UpgradeData;[Lnet/minecraft/world/level/chunk/LevelChunkSection;Lnet/minecraft/world/ticks/ProtoChunkTicks;Lnet/minecraft/world/ticks/ProtoChunkTicks;Lnet/minecraft/world/level/LevelHeightAccessor;Lnet/minecraft/core/Registry;Lnet/minecraft/world/level/levelgen/blending/BlendingData;)V",
            at = @At("RETURN"))
    private void c2me$rememberShape(ChunkPos pos, UpgradeData upgradeData, LevelChunkSection[] sections,
                                    ProtoChunkTicks<Block> blockTicks, ProtoChunkTicks<Fluid> fluidTicks,
                                    LevelHeightAccessor heightAccessor, Registry<Biome> biomes,
                                    BlendingData blendingData, CallbackInfo ci) {
        this.c2me$minY = heightAccessor.getMinBuildHeight();
        this.c2me$maxY = heightAccessor.getMaxBuildHeight();
        this.c2me$minSection = heightAccessor.getMinSection();
    }

    /**
     * @author Sebastian Frenz
     * @reason Use the chunk's remembered shape instead of asking the level for it per read.
     */
    @Overwrite
    public BlockState getBlockState(BlockPos pos) {
        final int y = pos.getY();
        if (y < this.c2me$minY || y >= this.c2me$maxY) return c2me$VOID_AIR;
        final LevelChunkSection section = this.sections[(y >> 4) - this.c2me$minSection];
        return section.hasOnlyAir() ? c2me$AIR : section.getBlockState(pos.getX() & 15, y & 15, pos.getZ() & 15);
    }
}
