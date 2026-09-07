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
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Remembers the chunk a generation region last read from.
 *
 * <p>Features read terrain far more than they write it -- a tree checks its ground, a blob
 * scans down a column for its target, a placement counts layers -- and every read goes
 * {@code getBlockState -> getChunk(pos) -> getChunk(x, z) -> getChunk(x, z, status, create)}
 * through three interface dispatches, a bounds check and a list lookup before reaching the
 * chunk. Reads cluster: a feature works in one chunk at a time, so the chunk asked for is
 * almost always the one just asked for. Reads were 14% of all worldgen CPU with a third of
 * that in the lookup chain itself.
 *
 * <p>The remembered chunk carries its own position, so the check is against the chunk rather
 * than against separately stored coordinates, and there is no way for the two to disagree. A
 * region is built for one step of one chunk and used by that step's thread, but nothing here
 * would misbehave if it were shared: a stale reference is only ever a chunk that is still in
 * the region.
 */
@Mixin(WorldGenRegion.class)
public abstract class MixinWorldGenRegion {

    @Shadow
    public abstract ChunkAccess getChunk(int x, int z);

    @Unique
    private ChunkAccess c2me$lastChunk;

    @Unique
    private ChunkAccess c2me$chunkAt(int blockX, int blockZ) {
        final int x = blockX >> 4;
        final int z = blockZ >> 4;
        ChunkAccess chunk = this.c2me$lastChunk;
        if (chunk != null) {
            final ChunkPos pos = chunk.getPos();
            if (pos.x == x && pos.z == z) return chunk;
        }
        chunk = this.getChunk(x, z);
        this.c2me$lastChunk = chunk;
        return chunk;
    }

    /**
     * @author Sebastian Frenz
     * @reason Skip the lookup chain when the chunk is the one just read from.
     */
    @Overwrite
    public BlockState getBlockState(BlockPos pos) {
        return this.c2me$chunkAt(pos.getX(), pos.getZ()).getBlockState(pos);
    }

    /**
     * @author Sebastian Frenz
     * @reason Same as getBlockState.
     */
    @Overwrite
    public FluidState getFluidState(BlockPos pos) {
        return this.c2me$chunkAt(pos.getX(), pos.getZ()).getFluidState(pos);
    }

    /** Overrides {@code LevelReader}'s default, which every other positional read goes through. */
    public ChunkAccess getChunk(BlockPos pos) {
        return this.c2me$chunkAt(pos.getX(), pos.getZ());
    }
}
