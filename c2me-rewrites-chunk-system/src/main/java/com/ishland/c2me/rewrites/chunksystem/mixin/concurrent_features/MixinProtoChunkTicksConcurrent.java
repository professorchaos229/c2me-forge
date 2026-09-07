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

import net.minecraft.world.ticks.ProtoChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Serialises the tick list of a chunk still being generated: a set and a list a feature's
 * scheduled tick is added to, which two neighbours' features may now reach at once.
 */
@Mixin(ProtoChunkTicks.class)
public abstract class MixinProtoChunkTicksConcurrent<T> {

    @Shadow
    private void schedule(SavedTick<T> tick) {
        throw new AssertionError();
    }

    /**
     * @author c2me
     * @reason vanilla's body under a monitor
     */
    @Overwrite
    public void schedule(ScheduledTick<T> tick) {
        SavedTick<T> saved = new SavedTick<>(tick.type(), tick.pos(), 0, tick.priority());
        synchronized (this) {
            this.schedule(saved);
        }
    }
}
