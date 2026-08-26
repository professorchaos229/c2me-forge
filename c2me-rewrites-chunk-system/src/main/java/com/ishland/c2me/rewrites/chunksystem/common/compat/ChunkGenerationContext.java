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

package com.ishland.c2me.rewrites.chunksystem.common.compat;

import com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

import java.util.concurrent.Executor;

/**
 * What a generation step needs, bundled the way 1.21 bundles it.
 *
 * <p>1.21 passes a {@code WorldGenContext} around. 1.20.1 passes the same four things as
 * separate arguments to {@code ChunkStatus.generate}, pulled off the {@code ChunkMap} at the
 * call site. Bundling them here keeps the chunk system's call sites the shape upstream wrote
 * them, and puts the one place that knows where they come from behind a single constructor.
 *
 * <p>The executor is the odd one out: 1.21's context does not carry one, because a step knows
 * how to schedule itself. 1.20.1's {@code generate} takes it, and it matters what is passed --
 * vanilla hands it a mailbox that reorders work by chunk priority. The chunk system does its own
 * scheduling, so it passes its own.
 */
public record ChunkGenerationContext(ServerLevel level,
                                     ChunkGenerator generator,
                                     StructureTemplateManager structureManager,
                                     ThreadedLevelLightEngine lightEngine,
                                     Executor executor) {

    /** Reads the four collaborators off the chunk map, with the caller supplying the executor. */
    public static ChunkGenerationContext of(Object chunkMap, Executor executor) {
        IThreadedAnvilChunkStorage tacs = (IThreadedAnvilChunkStorage) chunkMap;
        return new ChunkGenerationContext(
                tacs.getWorld(),
                tacs.getChunkGenerator(),
                tacs.getStructureTemplateManager(),
                tacs.getLightingProvider(),
                executor);
    }

    /**
     * The status a chunk must already have reached for {@code status} to run on it.
     *
     * <p>Here rather than on the step because it is the caller, not the step, that has to decide
     * whether a neighbour is ready.
     */
    public static ChunkStatus requiredParent(ChunkStatus status) {
        return status.getParent();
    }
}
