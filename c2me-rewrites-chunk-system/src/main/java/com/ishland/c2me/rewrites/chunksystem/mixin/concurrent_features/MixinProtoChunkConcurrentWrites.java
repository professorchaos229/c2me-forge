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

package com.ishland.c2me.rewrites.chunksystem.mixin.concurrent_features;

import com.ishland.c2me.rewrites.chunksystem.common.IChunkWriteLock;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Serialises what a block write touches beside the block storage: the four heightmaps, the
 * post-processing lists, the block entity maps and the entity list of a chunk still being
 * generated. Each is a plain collection or bit array; with two neighbours' features writing
 * into the chunk at once they would race. The block storage itself is serialised per section
 * in {@link MixinLevelChunkSectionConcurrentWrites}, and the lock order is chunk, then section.
 *
 * <p>The lock is reentrant, so {@code addEntity(Entity)} calling {@code addEntity(CompoundTag)}
 * and {@code setBlockState} priming heightmaps through {@code getOrCreateHeightmapUnprimed} are
 * fine. Every return of the injected methods releases it; a throw inside one does not, and a
 * throw inside a block write already leaves the chunk broken.
 */
@Mixin(ProtoChunk.class)
public abstract class MixinProtoChunkConcurrentWrites {

    private static final String SET_BLOCK_STATE = "setBlockState(Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;";

    @Unique
    private ReentrantLock c2me$lock() {
        return ((IChunkWriteLock) this).c2me$writeLock();
    }

    @Unique
    private void c2me$release() {
        ReentrantLock lock = c2me$lock();
        if (lock.isHeldByCurrentThread()) lock.unlock();
    }

    @Inject(method = SET_BLOCK_STATE, at = @At("HEAD"))
    private void c2me$lockSetBlockState(BlockPos pos, BlockState state, boolean moved, CallbackInfoReturnable<BlockState> cir) {
        c2me$lock().lock();
    }

    @Inject(method = SET_BLOCK_STATE, at = @At("RETURN"))
    private void c2me$unlockSetBlockState(BlockPos pos, BlockState state, boolean moved, CallbackInfoReturnable<BlockState> cir) {
        c2me$release();
    }

    @Inject(method = "markPosForPostprocessing(Lnet/minecraft/core/BlockPos;)V", at = @At("HEAD"))
    private void c2me$lockMark(BlockPos pos, CallbackInfo ci) {
        c2me$lock().lock();
    }

    @Inject(method = "markPosForPostprocessing(Lnet/minecraft/core/BlockPos;)V", at = @At("RETURN"))
    private void c2me$unlockMark(BlockPos pos, CallbackInfo ci) {
        c2me$release();
    }

    @Inject(method = "addPackedPostProcess(SI)V", at = @At("HEAD"))
    private void c2me$lockPacked(short packed, int section, CallbackInfo ci) {
        c2me$lock().lock();
    }

    @Inject(method = "addPackedPostProcess(SI)V", at = @At("RETURN"))
    private void c2me$unlockPacked(short packed, int section, CallbackInfo ci) {
        c2me$release();
    }

    @Inject(method = "addEntity(Lnet/minecraft/nbt/CompoundTag;)V", at = @At("HEAD"))
    private void c2me$lockEntity(CompoundTag tag, CallbackInfo ci) {
        c2me$lock().lock();
    }

    @Inject(method = "addEntity(Lnet/minecraft/nbt/CompoundTag;)V", at = @At("RETURN"))
    private void c2me$unlockEntity(CompoundTag tag, CallbackInfo ci) {
        c2me$release();
    }

    @Inject(method = "setBlockEntity(Lnet/minecraft/world/level/block/entity/BlockEntity;)V", at = @At("HEAD"))
    private void c2me$lockBlockEntity(BlockEntity entity, CallbackInfo ci) {
        c2me$lock().lock();
    }

    @Inject(method = "setBlockEntity(Lnet/minecraft/world/level/block/entity/BlockEntity;)V", at = @At("RETURN"))
    private void c2me$unlockBlockEntity(BlockEntity entity, CallbackInfo ci) {
        c2me$release();
    }

    @Inject(method = "removeBlockEntity(Lnet/minecraft/core/BlockPos;)V", at = @At("HEAD"))
    private void c2me$lockRemove(BlockPos pos, CallbackInfo ci) {
        c2me$lock().lock();
    }

    @Inject(method = "removeBlockEntity(Lnet/minecraft/core/BlockPos;)V", at = @At("RETURN"))
    private void c2me$unlockRemove(BlockPos pos, CallbackInfo ci) {
        c2me$release();
    }
}
