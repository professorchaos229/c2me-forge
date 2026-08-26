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

package com.ishland.c2me.fixes.worldgen.vanilla_bugs.mixin.ensure_chunk_status_before_callback;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.FullChunkStatus;
import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

@Mixin(ChunkHolder.class)
public abstract class MixinChunkHolder {

    @Shadow public abstract CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getTickingChunkFuture();

    @Shadow public abstract CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getFullChunkFuture();

    @Shadow public abstract CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getEntityTickingChunkFuture();

    /*
     * The call being wrapped sits in a lambda, not in a named method: scheduleFullChunkPromotion
     * defers onFullChunkStatusChange onto an executor. Yarn's method_31412 is that lambda, and
     * its 1.20.1 counterpart has no name in the sources either -- lambda$scheduleFullChunkPromotion$6
     * was read out of the compiled ChunkHolder, by finding which of the three lambdas in that
     * method actually calls onFullChunkStatusChange. tools/check_mixin_targets.py cannot verify a
     * synthetic name, so it reports this one as unresolvable rather than passing it.
     *
     * demoteFullChunk calls the same method directly and is deliberately not wrapped: a demotion
     * has no future to have completed, which is what the INACCESSIBLE case below says.
     */
    @WrapWithCondition(method = "lambda$scheduleFullChunkPromotion$6", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;onFullChunkStatusChange(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/server/level/FullChunkStatus;)V"))
    private boolean ensureChunkStatusBeforeCallback(ChunkMap instance, ChunkPos chunkPos, FullChunkStatus levelType) {
        return switch (levelType) {
            case INACCESSIBLE -> true;
            case FULL -> this.c2me$isStatusReached(this.getFullChunkFuture());
            case BLOCK_TICKING -> this.c2me$isStatusReached(this.getTickingChunkFuture());
            case ENTITY_TICKING -> this.c2me$isStatusReached(this.getEntityTickingChunkFuture());
        };
    }

    @Unique
    private boolean c2me$isStatusReached(CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> future) {
        return future.isDone() && !future.isCompletedExceptionally() && future.join().left().isPresent();
    }

}
