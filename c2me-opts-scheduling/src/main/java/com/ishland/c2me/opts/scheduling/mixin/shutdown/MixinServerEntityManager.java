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

package com.ishland.c2me.opts.scheduling.mixin.shutdown;

import com.ishland.c2me.opts.scheduling.common.ITryFlushable;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.function.Consumer;

@Mixin(PersistentEntitySectionManager.class)
public abstract class MixinServerEntityManager<T> implements ITryFlushable {

    @Shadow
    private LongSet getAllChunksToSave() {
        throw new AssertionError();
    }

    @Shadow @Final private EntityPersistentStorage<T> permanentStorage;

    @Shadow
    private void processPendingLoads() {
        throw new AssertionError();
    }

    @Shadow @Final private Long2ObjectMap<Visibility> chunkVisibility;

    @Shadow
    private boolean processChunkUnload(long chunkPos) {
        throw new AssertionError();
    }

    @Shadow
    private boolean storeChunkSections(long chunkPos, Consumer<T> action) {
        throw new AssertionError();
    }

    public boolean c2me$tryFlush() {
        LongSet longSet = this.getAllChunksToSave();

        if(!longSet.isEmpty()) {
            this.permanentStorage.flush(false);
            this.processPendingLoads();
            longSet.removeIf((pos) -> {
                boolean bl = this.chunkVisibility.get(pos) == Visibility.HIDDEN;
                return bl ? this.processChunkUnload(pos) : this.storeChunkSections(pos, (entity) -> {
                });
            });
        }

        this.permanentStorage.flush(true);
        return longSet.isEmpty();
    }

}
