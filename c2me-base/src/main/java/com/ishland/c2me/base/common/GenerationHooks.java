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

package com.ishland.c2me.base.common;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.function.BiConsumer;

/**
 * Points in the chunk system's flow that other modules may want to know about ahead of time.
 *
 * <p>The chunk system decides to run a chunk's step some milliseconds before a worker picks
 * the task up, and a module that can prepare something for the step in that gap -- on another
 * thread, on another device -- wants to hear about the decision, not the start. The chunk
 * system cannot depend on such a module, so it publishes through here and the module registers.
 *
 * <p>Handlers run on the scheduler's thread and must return at once.
 */
public final class GenerationHooks {

    /**
     * Called when a chunk's structure-starts step has been scheduled: its dependencies are met
     * and the task is queued, but has not necessarily started.
     */
    public static volatile BiConsumer<ServerLevel, ChunkPos> structureStartsScheduled;

    private GenerationHooks() {
    }

    public static void onStructureStartsScheduled(ServerLevel level, ChunkPos pos) {
        BiConsumer<ServerLevel, ChunkPos> handler = structureStartsScheduled;
        if (handler != null) handler.accept(level, pos);
    }
}
