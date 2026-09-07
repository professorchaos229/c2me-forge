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

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Serialises block writes per section, so that the features of neighbouring chunks may write
 * into one chunk at once.
 *
 * <p>A section write is the palette container's set plus three counters; vanilla guards the
 * container with a threading detector that throws on a second thread and updates the counters
 * unguarded, both on the strength of the 3x3 lock that keeps a second thread away. With that
 * lock down to the chunk itself, this monitor is what keeps the writers apart: the detector
 * inside {@code getAndSet} then never sees two threads, and the counters stay right.
 *
 * <p>{@code acquire} and {@code release} exist only to hold that detector across an ore
 * feature's whole placement ({@code BulkSectionAccess}). Held that long, and by several
 * features over the same sections in whatever order they reach them, they would deadlock or
 * throw; they become nothing, and every write the bulk access makes goes through the monitor
 * here instead.
 */
@Mixin(LevelChunkSection.class)
public abstract class MixinLevelChunkSectionConcurrentWrites {

    @Shadow @Final private PalettedContainer<BlockState> states;
    @Shadow private short nonEmptyBlockCount;
    @Shadow private short tickingBlockCount;
    @Shadow private short tickingFluidCount;

    /**
     * @author c2me
     * @reason vanilla's body under a monitor: two threads may write one section at once
     */
    @Overwrite
    public BlockState setBlockState(int x, int y, int z, BlockState state, boolean useLocks) {
        synchronized (this) {
            BlockState old = useLocks
                    ? this.states.getAndSet(x, y, z, state)
                    : this.states.getAndSetUnchecked(x, y, z, state);
            FluidState oldFluid = old.getFluidState();
            FluidState newFluid = state.getFluidState();
            if (!old.isAir()) {
                --this.nonEmptyBlockCount;
                if (old.isRandomlyTicking()) {
                    --this.tickingBlockCount;
                }
            }
            if (!oldFluid.isEmpty()) {
                --this.tickingFluidCount;
            }
            if (!state.isAir()) {
                ++this.nonEmptyBlockCount;
                if (state.isRandomlyTicking()) {
                    ++this.tickingBlockCount;
                }
            }
            if (!newFluid.isEmpty()) {
                ++this.tickingFluidCount;
            }
            return old;
        }
    }

    /**
     * @author c2me
     * @reason the detector must not be held across a whole feature; see the class comment
     */
    @Overwrite
    public void acquire() {
    }

    /**
     * @author c2me
     * @reason see acquire
     */
    @Overwrite
    public void release() {
    }
}
