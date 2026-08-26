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

package com.ishland.c2me.rewrites.chunksystem.common.fapi;

import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.ChunkEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fires the chunk lifecycle events other mods listen for.
 *
 * <p>This is not optional politeness. The chunk system replaces vanilla's scheduler, and with it
 * the code paths that would normally post these events -- so without firing them here, every mod
 * in the pack that reacts to a chunk loading or unloading simply stops hearing about it, with no
 * error anywhere. Upstream calls Fabric API's {@code ServerChunkEvents}; the Forge equivalent is
 * {@code ChunkEvent} on the main event bus, which is what the rest of a Forge pack listens to.
 *
 * <p>Exceptions are caught and logged rather than propagated, keeping upstream's behaviour: a
 * listener from some other mod throwing must not take chunk loading down with it.
 */
public class LifecycleEventInvoker {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleEventInvoker.class);

    public static void invokeChunkLoaded(ServerLevel world, LevelChunk chunk, boolean newChunk) {
        try {
            MinecraftForge.EVENT_BUS.post(new ChunkEvent.Load(chunk, newChunk));
        } catch (Throwable t) {
            LOGGER.error("Failed to invoke chunk load event (world={}, pos={}, newChunk={})",
                    world, chunk.getPos(), newChunk, t);
        }
    }

    public static void invokeChunkUnload(ServerLevel world, LevelChunk chunk) {
        try {
            MinecraftForge.EVENT_BUS.post(new ChunkEvent.Unload(chunk));
        } catch (Throwable t) {
            LOGGER.error("Failed to invoke chunk unload event (world={}, pos={})",
                    world, chunk.getPos(), t);
        }
    }

    /**
     * Whether the level-type-change event is worth computing its arguments for.
     *
     * <p>Always false here. Fabric API has a CHUNK_LEVEL_TYPE_CHANGE event and upstream checks
     * whether anything is actually listening before doing the work to fire it; Forge has no
     * counterpart, so there is nothing to fire and nothing to prepare for. Kept as a method
     * rather than deleted so the call sites stay identical to upstream's, and so this comment
     * sits where someone would look when Forge grows an equivalent.
     */
    public static boolean needsInvokeChunkLevelTypeChange() {
        return false;
    }

    /** No-op: see {@link #needsInvokeChunkLevelTypeChange()}. */
    public static void invokeChunkLevelTypeChange(ServerLevel world, LevelChunk chunk,
                                                  FullChunkStatus oldLevelType,
                                                  FullChunkStatus newLevelType) {
    }

}
