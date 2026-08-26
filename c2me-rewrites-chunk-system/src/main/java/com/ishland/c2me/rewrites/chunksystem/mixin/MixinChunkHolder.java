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

package com.ishland.c2me.rewrites.chunksystem.mixin;

import com.ishland.c2me.rewrites.chunksystem.common.NewChunkHolderVanillaInterface;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.server.level.ChunkHolder;
import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

@Mixin(ChunkHolder.class)
public class MixinChunkHolder {

    @Shadow private volatile CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> fullChunkFuture;

    @Shadow private volatile CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> tickingChunkFuture;

    @Shadow private volatile CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> entityTickingChunkFuture;

    @Shadow private CompletableFuture<?> pendingFullStateConfirmation;

    @WrapWithCondition(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkHolder;setTicketLevel(I)V"))
    private boolean noopSetLevel(ChunkHolder instance, int level) {
        //noinspection ConstantValue
        return !((Object) this instanceof NewChunkHolderVanillaInterface);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void failFastIncompatibility(CallbackInfo ci) {
        //noinspection ConstantValue
        if (((Object) this instanceof NewChunkHolderVanillaInterface)) {
            this.fullChunkFuture = null;
            this.tickingChunkFuture = null;
            this.entityTickingChunkFuture = null;
            this.pendingFullStateConfirmation = null;
            // Upstream also nulls savingFuture here. 1.20.1 has no counterpart: the nearest
            // field, chunkToSave, is not a save-in-progress marker but the chunk itself, and
            // vanilla still reads it -- ChunkMap.processUnloads walks visibleChunkMap every
            // tick and calls saveChunkIfNeeded, which dereferences it. Left at the completed
            // null future vanilla initialises it to, that check declines the save on its own,
            // which is the wanted outcome: the new system saves through ReadFromDiskAsync, and
            // vanilla's periodic save must stay out of it. Nulling it instead crashed the
            // server on its first tick after generation.
        }
    }

}
