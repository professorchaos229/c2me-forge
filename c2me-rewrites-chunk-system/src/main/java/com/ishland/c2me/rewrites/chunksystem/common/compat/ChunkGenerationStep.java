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
 * One step of chunk generation, as 1.21 models it, expressed in terms of 1.20.1's ChunkStatus.
 *
 * <p>The two versions describe the same pipeline in different shapes. 1.21 has {@code ChunkStep}
 * objects that carry their own dependency table and know how to run themselves; 1.20.1 has a
 * {@code ChunkStatus} enum-like with a fixed range, a parent, and generate/load methods that the
 * caller feeds a list of neighbours. The chunk system is written against the former, so rather
 * than rewrite its scheduler this reads the latter and answers the same questions.
 *
 * <h2>Where the dependency table comes from</h2>
 *
 * <p>Not invented. 1.20.1 computes exactly this in {@code ChunkMap.getDependencyStatus}: a
 * neighbour at Chebyshev distance zero must have reached this status's parent, and one further
 * out must have reached whatever status sits that many steps back from the full chunk. That is
 * the same relation 1.21 spells out per step in a table, so reading it back out of the vanilla
 * rule keeps the two in agreement without either side guessing.
 *
 * <p>{@code blockStateWriteRadius} has no 1.20.1 counterpart at all. The chunk system uses it
 * only to size the worldgen lock, so the status's own range is used: it is the distance vanilla
 * itself requires neighbours to be present over, which is an upper bound on what the step can
 * touch. Erring high costs concurrency; erring low would let two threads write the same chunk.
 */
public final class ChunkGenerationStep {

    private final ChunkStatus status;
    private final boolean loading;

    ChunkGenerationStep(ChunkStatus status, boolean loading) {
        this.status = status;
        this.loading = loading;
    }

    public ChunkStatus status() {
        return this.status;
    }

    /** True for the load path, which reuses saved data instead of generating it. */
    public boolean isLoading() {
        return this.loading;
    }

    public GenerationDependencies directDependencies() {
        return new GenerationDependencies(this.status);
    }

    /**
     * How far this step may write block states, used to size the lock it is run under.
     *
     * <p>The status's range: see the class comment for why an over-estimate is the safe side of
     * this particular error.
     */
    public int blockStateWriteRadius() {
        return this.status.getRange();
    }

    /**
     * The statuses this step's neighbours must have reached, by distance.
     *
     * <p>A thin reading of vanilla's own rule rather than a table of its own, so the two cannot
     * drift apart.
     */
    public static final class GenerationDependencies {

        private final ChunkStatus status;

        GenerationDependencies(ChunkStatus status) {
            this.status = status;
        }

        /** The furthest neighbour this step depends on. */
        public int getMaxLevel() {
            return this.status.getRange();
        }

        /** The status a neighbour at Chebyshev distance {@code level} must have reached. */
        public ChunkStatus get(int level) {
            if (level == 0) {
                return this.status.getParent();
            }
            return ChunkStatus.getStatusAroundFullChunk(ChunkStatus.getDistance(this.status) + level);
        }
    }
}
