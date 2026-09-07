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

import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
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
 * <h2>Where the write radii come from</h2>
 *
 * <p>Also not invented. 1.20.1 states each step's block-state write radius outright, as the last
 * argument to the {@code WorldGenRegion} it builds, and enforces it at runtime in
 * {@code WorldGenRegion.ensureCanWrite} -- a write outside it is refused and logged as
 * "Detected setBlock in a far chunk". That is the same quantity 1.21 names
 * {@code blockStateWriteRadius}, so the table below is read off vanilla rather than guessed at.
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
        return new GenerationDependencies(this.status, this.loading);
    }

    /**
     * How far this step may write block states, used to size the worldgen lock it runs under.
     *
     * <p>These are vanilla's own numbers, taken from the {@code WorldGenRegion} each status
     * constructs and enforced by {@code ensureCanWrite}: -1 for the steps that write no block
     * states at all, 0 for the ones confined to their own chunk, and 1 for features, which is
     * the one step allowed to spill into its neighbours.
     *
     * <p>This was previously {@code status.getRange()}, on the reasoning that over-locking is
     * the safe side of the error. It is safe, and it is also most of the cost: getRange is the
     * *dependency* radius, up to 8, so every step ran holding a 17x17 exclusion instead of a
     * 1x1 or 3x3 one. Generation used 2 of 12 worker threads and ran at ~36 chunks/s. The
     * dependency radius is still used, separately, to decide which neighbours must be present --
     * conflating the two is what made the lock enormous.
     *
     * <p>An unrecognised status falls back to the old over-estimate. A modded status could write
     * anywhere, and a lock that is too small is not a slow build, it is two threads writing the
     * same chunk.
     */
    public int blockStateWriteRadius() {
        if (this.status == ChunkStatus.FEATURES) {
            return 1;
        }
        if (this.status == ChunkStatus.NOISE
                || this.status == ChunkStatus.SURFACE
                || this.status == ChunkStatus.CARVERS) {
            return 0;
        }
        if (this.status == ChunkStatus.EMPTY
                || this.status == ChunkStatus.STRUCTURE_STARTS
                || this.status == ChunkStatus.STRUCTURE_REFERENCES
                || this.status == ChunkStatus.BIOMES
                || this.status == ChunkStatus.INITIALIZE_LIGHT
                || this.status == ChunkStatus.LIGHT
                || this.status == ChunkStatus.SPAWN
                || this.status == ChunkStatus.FULL) {
            return -1;
        }
        return this.status.getRange();
    }


    /**
     * Runs this step, the way 1.21's {@code ChunkStep.run} does.
     *
     * <p>Three things have to be bridged and none of them is only typing.
     *
     * <p><b>The neighbours are a flat list.</b> 1.21 passes a region and lets the step take what
     * it wants; 1.20.1 takes a {@code List<ChunkAccess>} it indexes itself, and picks the target
     * out of it as the middle element. {@link BoundedRegionArray#toList} produces exactly that
     * order, which is why the array is stored in it.
     *
     * <p><b>The full-chunk callback is never used here.</b> Vanilla passes a function that turns
     * a proto-chunk into a full one, and only {@code ChunkStatus.FULL} calls it. This delegate
     * never runs FULL -- {@code NewChunkStatus} skips it and hands it to {@code ServerAccessible}
     * -- so the callback throws instead of doing something plausible. If that ever fires, the
     * pipeline has changed shape and silence would be the wrong answer.
     *
     * <p><b>Failure is a value.</b> 1.20.1 returns {@code Either<ChunkAccess, ChunkLoadingFailure>}
     * where the chunk system expects a future that completes or fails, so the Either is unwrapped
     * here. UNLOADED is not an error -- the chunk went away while this was queued, which the
     * scheduler handles -- so it gets its own exception type rather than being flattened in with
     * real failures.
     */
    public CompletableFuture<ChunkAccess> run(ChunkGenerationContext context,
                                              List<ChunkAccess> neighbours,
                                              ChunkAccess chunk) {
        Function<ChunkAccess, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>>
                fullChunkConversion = ignored -> {
            throw new IllegalStateException(
                    "vanilla asked " + this.status + " to convert a chunk to full; this delegate "
                            + "never runs FULL, so the generation pipeline is not the shape this "
                            + "was written against");
        };

        CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> future =
                this.loading
                        ? this.status.load(context.level(), context.structureManager(),
                                context.lightEngine(), fullChunkConversion, chunk)
                        : this.status.generate(context.executor(), context.level(),
                                context.generator(), context.structureManager(),
                                context.lightEngine(), fullChunkConversion, neighbours);

        return future.thenCompose(either -> either.map(
                CompletableFuture::completedFuture,
                failure -> CompletableFuture.failedFuture(new ChunkNotLoadedException(failure))));
    }

    /** A step that could not run because its chunk is gone. Expected, not a fault. */
    public static final class ChunkNotLoadedException extends RuntimeException {
        public ChunkNotLoadedException(ChunkHolder.ChunkLoadingFailure failure) {
            super("chunk unavailable: " + failure, null, false, false);
        }
    }
}
