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

package com.ishland.c2me.opts.scheduling.mixin.idle_tasks.autosave.enhanced_autosave;

import com.ishland.c2me.opts.scheduling.common.idle_tasks.IThreadedAnvilChunkStorage;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectBidirectionalIterator;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ConcurrentModificationException;

@Mixin(ChunkMap.class)
public abstract class MixinThreadedAnvilChunkStorage implements IThreadedAnvilChunkStorage {

    @Shadow private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    @Shadow
    private boolean saveChunkIfNeeded(ChunkHolder chunkHolder) {
        throw new AssertionError();
    }

    @Shadow @Final private BlockableEventLoop<Runnable> mainThreadExecutor;

    @Shadow @Final private ServerLevel level;
    @Unique
    private static final int c2me$maxSearchPerCall = 128;

    /*
     * The iterator is kept across calls so one autosave pass can resume where the last stopped,
     * and it is invalidated by checking whether the map object itself was replaced.
     *
     * That guard has to watch the right map. Upstream watches the updating map, because 1.21
     * replaces it on promotion. 1.20.1 is the other way round: promoteChunkMap assigns
     * visibleChunkMap = updatingChunkMap.clone(), so the *visible* map is replaced and the
     * updating one is mutated in place. Iterating the updating map here meant the guard never
     * fired, the iterator went stale, and shutdown died with an ArrayIndexOutOfBoundsException
     * from inside fastutil -- 792 out of bounds for length 513.
     *
     * Iterating the visible map is also the more correct of the two: it is the set vanilla
     * itself walks in saveAllChunks and processUnloads, and it does not change between
     * promotions, so an iterator over it stays valid for exactly as long as the guard says.
     */
    @Unique
    private ObjectBidirectionalIterator<Long2ObjectMap.Entry<ChunkHolder>> c2me$saveChunksIterator;
    @Unique
    private int c2me$saveChunksIteratorHash = 0;

    @Inject(method = "tick", at = @At("RETURN"))
    private void onTick(CallbackInfo ci) {
        if (this.c2me$saveChunksIterator == null || !this.c2me$saveChunksIterator.hasNext()) {
            c2me$enhancedAutoSaveUpdateIterator();
        }
    }

    @Unique
    @Override
    public boolean c2me$runOneChunkAutoSave() {
        if (!this.mainThreadExecutor.isSameThread()) {
            throw new ConcurrentModificationException("runOneChunkAutoSave called async");
        }

        if (this.level.noSave()) {
            return false;
        }

        if (this.c2me$saveChunksIteratorHash != System.identityHashCode(this.visibleChunkMap) || this.c2me$saveChunksIterator == null) {
            c2me$enhancedAutoSaveUpdateIterator();
        }

        int i = 0;
        final ObjectBidirectionalIterator<Long2ObjectMap.Entry<ChunkHolder>> iterator = this.c2me$saveChunksIterator;
        while (iterator.hasNext() && (i ++) < c2me$maxSearchPerCall) {
            final ChunkHolder chunkHolder = iterator.next().getValue();
            if (chunkHolder == null) continue;
            if (this.saveChunkIfNeeded(chunkHolder)) {
                return true;
            }
        }

        return false;
    }

    @Unique
    private void c2me$enhancedAutoSaveUpdateIterator() {
        final Long2ObjectLinkedOpenHashMap<ChunkHolder> chunkHolders1 = this.visibleChunkMap;
        final int identityHashCode = System.identityHashCode(chunkHolders1);
        this.c2me$saveChunksIterator = chunkHolders1.long2ObjectEntrySet().iterator();
        this.c2me$saveChunksIteratorHash = identityHashCode;
    }
}
