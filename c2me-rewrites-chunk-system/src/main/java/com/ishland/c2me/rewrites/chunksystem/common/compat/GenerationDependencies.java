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

/**
 * The statuses a step's neighbours must have reached, by distance.
 *
 * <p>1.21 spells this out as a table per step. This does not carry a table: 1.20.1 computes the
 * same relation in {@code ChunkMap.getDependencyStatus}, so reading it back out of the vanilla
 * rule keeps the two in agreement rather than leaving a second copy to drift.
 */
public final class GenerationDependencies {

    private final ChunkStatus status;

    GenerationDependencies(ChunkStatus status, boolean loading) {
        this.status = status;
    }

    /** The furthest neighbour this step depends on. */
    public int getMaxLevel() {
        return this.status.getRange();
    }

    /**
     * The status a neighbour at Chebyshev distance {@code level} must have reached.
     *
     * <p>Not to be raised above vanilla's ladder: a neighbour's reachable status is bounded by
     * its ticket level, so a requirement above the ladder waits forever. Concurrent neighbour
     * features keep a chunk's light initialisation apart from its neighbours' features with a
     * lock instead (see {@code VanillaWorldGenerationDelegate}).
     */
    public ChunkStatus get(int level) {
        if (level == 0) {
            return this.status.getParent();
        }
        return ChunkStatus.getStatusAroundFullChunk(ChunkStatus.getDistance(this.status) + level);
    }
}
