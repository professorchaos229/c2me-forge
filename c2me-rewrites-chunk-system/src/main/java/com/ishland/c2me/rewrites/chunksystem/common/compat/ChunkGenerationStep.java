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
import net.minecraft.world.level.chunk.ChunkStatus;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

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
     * here. UNLOADED is not an error -- it means the chunk went away while this was queued, which
     * the scheduler handles -- so it gets its own exception type rather than being flattened in
     * with real failures.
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

    /**
     * How far this step may write block states, used to size the lock it is run under.
     *
     * <p>The status's range: see the class comment for why an over-estimate is the safe side of
     * this particular error.
     */
    public int blockStateWriteRadius() {
        return this.status.getRange();
    }

}
