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

import net.minecraft.world.level.chunk.ChunkStatus;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The generation and loading pipelines, as 1.21's {@code ChunkPyramid} presents them.
 *
 * <p>1.21 builds two tables of {@code ChunkStep} up front, one for generating a chunk and one for
 * loading a saved one, and looks a step up by status. 1.20.1 has neither table: there is one
 * {@code ChunkStatus} per stage and the difference between generating and loading is only which
 * of its two methods you call. So a "step" here is just a status plus which of the two it stands
 * for, and the tables are lookups that build one on demand.
 *
 * <p>Cached per status rather than allocated per call because the chunk system asks for these on
 * every chunk at every stage, and they are immutable.
 */
public final class ChunkGenerationSteps {

    public static final Table GENERATION = new Table(false);
    public static final Table LOADING = new Table(true);

    private ChunkGenerationSteps() {
    }

    public static final class Table {

        private final boolean loading;
        private final Map<ChunkStatus, ChunkGenerationStep> steps = new ConcurrentHashMap<>();

        Table(boolean loading) {
            this.loading = loading;
        }

        public ChunkGenerationStep get(ChunkStatus status) {
            return this.steps.computeIfAbsent(status, s -> new ChunkGenerationStep(s, this.loading));
        }
    }
}
