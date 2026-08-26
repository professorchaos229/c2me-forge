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

package com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading_detections.readonly_protection;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.ticks.TickContainerAccess;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.ticks.BlackholeTickAccess;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(WorldGenRegion.class)
public abstract class MixinChunkRegion {

    @Shadow public abstract boolean ensureCanWrite(BlockPos pos);

    @Shadow @Final private static Logger LOGGER;

    @Shadow @Final private ChunkStatus generatingStatus;

    @Shadow @Final private ChunkAccess center;

    /*
     * Development-only, deliberately.
     *
     * These wrap the two WorldGenTickAccess suppliers in WorldGenRegion's field initialisers,
     * which are lambdas -- and a lambda's name is assigned by the compiler, so the Mojang-named
     * and SRG-named builds disagree about it. lambda$new$0 exists in one and not the other, and
     * @WrapMethod needs an exact name, so there is no spelling that binds in both.
     *
     * require = 0 makes that a no-op in production rather than a failed mixin apply, which would
     * take the whole server down. What is lost is a warning -- these detect scheduled-tick
     * access in a far chunk and substitute a blackhole -- and warnings are worth having in
     * development, which is where they still work.
     */
    @WrapMethod(method = "lambda$new$0", require = 0)
    private TickContainerAccess<Block> wrapBlockScheduledTick(BlockPos pos, Operation<TickContainerAccess<Block>> original) {
        if (this.ensureCanWrite(pos)) {
            return original.call(pos);
        } else {
            LOGGER.warn("Detected block scheduled tick access in a far chunk {}, pos: {}, status: {}, currently generating: {}", new ChunkPos(pos), pos, this.generatingStatus, this.center.getPos());
            return BlackholeTickAccess.emptyContainer();
        }
    }

    @WrapMethod(method = "lambda$new$1", require = 0)
    private TickContainerAccess<Fluid> wrapFluidScheduledTick(BlockPos pos, Operation<TickContainerAccess<Fluid>> original) {
        if (this.ensureCanWrite(pos)) {
            return original.call(pos);
        } else {
            LOGGER.warn("Detected fluid scheduled tick access in a far chunk {}, pos: {}, status: {}, currently generating: {}", new ChunkPos(pos), pos, this.generatingStatus, this.center.getPos());
            return BlackholeTickAccess.emptyContainer();
        }
    }

}
