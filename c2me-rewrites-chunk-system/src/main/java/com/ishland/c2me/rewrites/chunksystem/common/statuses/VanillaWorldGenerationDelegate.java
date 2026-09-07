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

package com.ishland.c2me.rewrites.chunksystem.common.statuses;

import com.ishland.c2me.base.common.scheduler.LockTokenImpl;
import com.ishland.c2me.base.common.scheduler.ScheduledTask;
import com.ishland.c2me.base.common.scheduler.SchedulingManager;
import com.ishland.c2me.base.common.threadstate.ThreadInstrumentation;
import com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkLoadingContext;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkState;
import com.ishland.c2me.rewrites.chunksystem.common.statuses.StepTiming;
import com.ishland.c2me.rewrites.chunksystem.common.NewChunkStatus;
import com.ishland.c2me.rewrites.chunksystem.common.threadstate.ChunkTaskWork;
import com.ishland.flowsched.executor.LockToken;
import com.ishland.flowsched.scheduler.Cancellable;
import com.ishland.flowsched.scheduler.ItemHolder;
import com.ishland.flowsched.scheduler.KeyStatusPair;
import io.reactivex.rxjava3.core.Completable;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import com.ishland.c2me.rewrites.chunksystem.common.compat.BoundedRegionArray;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import com.ishland.c2me.rewrites.chunksystem.common.compat.ChunkGenerationContext;
import com.ishland.c2me.rewrites.chunksystem.common.compat.ChunkGenerationStep;
import com.ishland.c2me.rewrites.chunksystem.common.compat.ChunkGenerationSteps;
import net.minecraft.world.level.chunk.ChunkStatus;
import com.ishland.c2me.rewrites.chunksystem.common.compat.GenerationDependencies;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

public class VanillaWorldGenerationDelegate extends NewChunkStatus {

    private static final Logger LOGGER = LoggerFactory.getLogger("VanillaWorldGenerationDelegate");

    private static KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependencyFromStep(ChunkGenerationStep step) {
        ArrayList<KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>> deps = new ArrayList<>();
        final GenerationDependencies directDependencies = step.directDependencies();
        for (int x = -directDependencies.getMaxLevel(); x <= directDependencies.getMaxLevel(); x++) {
            for (int z = -directDependencies.getMaxLevel(); z <= directDependencies.getMaxLevel(); z++) {
                if (x == 0 && z == 0) continue;
                final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext> dep =
                        new KeyStatusPair<>(
                                new ChunkPos(x, z), fromVanillaStatus(directDependencies.get(Math.max(Math.abs(x), Math.abs(z))))
                        );
                deps.add(dep);
            }
        }

        return deps.toArray(KeyStatusPair[]::new);
    }

    public static <T> CompletableFuture<T> runTaskWithLockRadius(ChunkPos target, int radius, SchedulingManager schedulingManager, Supplier<CompletableFuture<T>> action) {
        // A radius of zero touches only the chunk itself and never contends; tiles would only
        // make it exclude its neighbours for nothing.
        if (com.ishland.c2me.rewrites.chunksystem.common.Config.tileLocking && radius > 0) {
            return runTaskWithTileLock(target, radius, schedulingManager, action);
        }
        return runTaskWithLockArea(target.x - radius, target.z - radius, radius * 2 + 1, radius * 2 + 1, schedulingManager, action);
    }

    /**
     * Locks the tiles this step's writes reach into, rather than the chunks.
     *
     * <p>The write area is the same square the per-chunk lock covers; this just names it by the
     * tiles it overlaps, which is one token when the chunk is in a tile's interior and up to four
     * at a corner. Strictly more conservative than locking the chunks: two overlapping write
     * areas share a chunk, that chunk belongs to exactly one tile, and both tasks lock it.
     */
    public static <T> CompletableFuture<T> runTaskWithTileLock(ChunkPos target, int radius, SchedulingManager schedulingManager, Supplier<CompletableFuture<T>> action) {
        final int shift = com.ishland.c2me.rewrites.chunksystem.common.Config.tileShift;
        final int minTileX = (target.x - radius) >> shift;
        final int maxTileX = (target.x + radius) >> shift;
        final int minTileZ = (target.z - radius) >> shift;
        final int maxTileZ = (target.z + radius) >> shift;
        ObjectArrayList<LockToken> lockTargets =
                new ObjectArrayList<>((maxTileX - minTileX + 1) * (maxTileZ - minTileZ + 1));
        for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
            for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                lockTargets.add(new LockTokenImpl(schedulingManager.getId(),
                        ChunkPos.asLong(tileX, tileZ), LockTokenImpl.Usage.WORLDGEN_TILE));
            }
        }
        final ScheduledTask<T> task = new ScheduledTask<>(
                ChunkPos.asLong(target.x, target.z),
                action,
                lockTargets.toArray(LockToken[]::new));
        schedulingManager.enqueue(task);
        return task.getFuture();
    }

    public static <T> CompletableFuture<T> runTaskWithLockArea(int baseChunkX, int baseChunkZ, int sizeX, int sizeZ, SchedulingManager schedulingManager, Supplier<CompletableFuture<T>> action) {
        ObjectArrayList<LockToken> lockTargets = new ObjectArrayList<>(sizeX * sizeZ + 1);
        for (int dx = 0; dx < sizeX; dx++)
            for (int dz = 0; dz < sizeZ; dz++)
                lockTargets.add(new LockTokenImpl(schedulingManager.getId(), ChunkPos.asLong(baseChunkX + dx, baseChunkZ + dz), LockTokenImpl.Usage.WORLDGEN));

        final ScheduledTask<T> task = new ScheduledTask<>(
                ChunkPos.asLong(baseChunkX, baseChunkZ),
                action,
                lockTargets.toArray(LockToken[]::new));
        schedulingManager.enqueue(task);
        return task.getFuture();
    }

    /**
     * {@code -Dc2me.unsafeLockRadius=N} forces every worldgen step's lock radius to N.
     *
     * <p>-1, the default, means "use the step's real block-state write radius", which is the only
     * correct setting. See the comment at the use site.
     */
    private static final int UNSAFE_LOCK_RADIUS =
            Integer.getInteger("c2me.unsafeLockRadius", -1);

    /**
     * {@code -Dc2me.featuresLockRadius=N} sets the features step's lock radius alone. 1 is
     * vanilla's write radius and the default; larger values over-lock, which is safe and is how
     * the cost of the lock is measured (a run at 2 against a run at 1); 0 is the unsafe radius
     * described above, for that step only.
     */
    private static final int FEATURES_LOCK_RADIUS =
            com.ishland.c2me.rewrites.chunksystem.common.compat.VanillaWorldGenerationDelegateConfig.FEATURES_LOCK_RADIUS;

    private final ChunkStatus status;
    private final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] genDeps;
    private final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] loadDeps;
    private final int genDepsRadius;
    private final int loadDepsRadius;
    @Nullable
    private final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] toRemove;
    @Nullable
    private final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] toAdd;

    public VanillaWorldGenerationDelegate(int ordinal, ChunkStatus status) {
        super(ordinal, status);
        this.status = status;
        final ChunkGenerationStep genStep = ChunkGenerationSteps.GENERATION.get(status);
        final ChunkGenerationStep loadStep = ChunkGenerationSteps.LOADING.get(status);
        this.genDeps = getDependencyFromStep(genStep);
        this.loadDeps = getDependencyFromStep(loadStep);
        this.genDepsRadius = genStep.directDependencies().getMaxLevel();
        this.loadDepsRadius = loadStep.directDependencies().getMaxLevel();

        if (this.genDeps.length != this.loadDeps.length) {
            ObjectOpenHashSet<KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>> toRemove = new ObjectOpenHashSet<>(genDeps);
            toRemove.removeAll(List.of(loadDeps));
            this.toRemove = toRemove.toArray(KeyStatusPair[]::new);

            ObjectOpenHashSet<KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>> toAdd = new ObjectOpenHashSet<>(loadDeps);
            toAdd.removeAll(List.of(genDeps));
            this.toAdd = toAdd.toArray(KeyStatusPair[]::new);
        } else {
            if (Arrays.equals(this.genDeps, this.loadDeps)) {
                this.toRemove = EMPTY_DEPENDENCIES;
                this.toAdd = EMPTY_DEPENDENCIES;
            } else {
                LOGGER.warn("VanillaWorldGenerationDelegate with status {} has the same dependencies length for generation and loading", status);
                this.toRemove = null;
                this.toAdd = null;
            }
        }
    }

    @Override
    public Completable upgradeToThis(ChunkLoadingContext context, Cancellable cancellable) {
//        if (context.holder().getKey().equals(new ChunkPos(100, 100)) && this.status == ChunkStatus.FEATURES) {
//            throw new RuntimeException("boom");
//        }
        final ChunkState state = context.holder().getItem().get();
        if (state.reachedStatus().isOrAfter(this.status)) {
            return Completable.complete();
        }
        final ChunkGenerationContext chunkGenerationContext =
                ChunkGenerationContext.of(context.tacs(), Runnable::run);
        ChunkAccess chunk = state.chunk();
        if (chunk.getStatus().isOrAfter(status)) {
            BoundedRegionArray<ChunkHolder> boundedRegionArray = BoundedRegionArray.create(chunk.getPos().x, chunk.getPos().z, this.loadDepsRadius, (x, z) -> context.theChunkSystem().getHolder(new ChunkPos(x, z)).getUserData().get());
            try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, true))) {
                return Completable.defer(() -> Completable.fromCompletionStage(
                        ChunkGenerationSteps.LOADING.get(status)
                                .run(chunkGenerationContext, boundedRegionArray.toList(ChunkHolder::getLastAvailable), chunk)
                                .whenComplete((chunk1, throwable) -> {
                                    if (chunk1 != null) {
                                        context.holder().getItem().set(new ChunkState(chunk1, (ProtoChunk) chunk1, this.status, chunk1 instanceof ImposterProtoChunk));
                                    }
                                })
                ));
            }
        } else {
            final ChunkGenerationStep step = ChunkGenerationSteps.GENERATION.get(status);

            BoundedRegionArray<ChunkHolder> boundedRegionArray = BoundedRegionArray.create(chunk.getPos().x, chunk.getPos().z, this.genDepsRadius, (x, z) -> context.theChunkSystem().getHolder(new ChunkPos(x, z)).getUserData().get());

            // DIAGNOSTIC ONLY, and deliberately incorrect when set. The worldgen lock covers
            // the square a step may write block states into, so shrinking it lets neighbouring
            // chunks write the same blocks concurrently -- a data race on chunk storage and
            // corrupt terrain. It exists to put a number on what lock contention actually costs:
            // if generation is no faster with the locks gone, no scheme for loosening them can
            // pay, and the question is closed without designing one. Never set this on a world.
            // With neighbours' features running at once (features radius 0), a chunk's light
            // initialisation reads the chunk's blocks while a neighbour's features may still write
            // into it; locking the 3x3 for that short step keeps the two apart, which vanilla's
            // ladder cannot be asked to do (a neighbour reaches no status past its ticket level).
            int radius = Math.max(0, UNSAFE_LOCK_RADIUS >= 0
                    ? UNSAFE_LOCK_RADIUS
                    : this.status == ChunkStatus.FEATURES ? FEATURES_LOCK_RADIUS
                    : this.status == ChunkStatus.INITIALIZE_LIGHT && FEATURES_LOCK_RADIUS == 0 ? 1
                    : step.blockStateWriteRadius());
            // The gap between here and the task's first instruction is what a module that can
            // prepare something for the step -- on another thread or device -- gets to use.
            if (this.status == ChunkStatus.STRUCTURE_STARTS) {
                com.ishland.c2me.base.common.GenerationHooks.onStructureStartsScheduled(
                        chunkGenerationContext.level(), chunk.getPos());
            }
            return Completable.defer(() -> Completable.fromCompletionStage(runTaskWithLockRadius(chunk.getPos(), radius, context.schedulingManager(),
                    () -> {
                        try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, true))) {
                            final long c2meStepBegan = StepTiming.ENABLED ? System.nanoTime() : 0L;
                            // Naming the step for the duration of the call, so that a phase timer
                            // on a call site shared between steps -- getStartForStructure is used
                            // by structure_starts and structure_references both -- can say which
                            // one it is under. Only the synchronous part of the step is covered,
                            // which is where the structure work happens.
                            final ChunkStatus c2mePreviousStep = StepTiming.enterStep(this.status);
                            try {
                                return step.run(chunkGenerationContext, boundedRegionArray.toList(ChunkHolder::getLastAvailable), chunk)
                                        .whenComplete((chunk1, throwable) -> {
                                            if (StepTiming.ENABLED) {
                                                long c2meStepEnded = System.nanoTime();
                                                StepTiming.record(this.status, c2meStepEnded - c2meStepBegan);
                                                StepTiming.recordChunkStep(chunk.getPos().toLong(), this.status,
                                                        c2meStepBegan, c2meStepEnded);
                                            }
                                            // The blocks are final once the neighbours' features are done, which
                                            // initialize-light waits for under concurrent features.
                                            if (ChunkValidation.ENABLED && chunk1 != null
                                                    && this.status == ChunkStatus.INITIALIZE_LIGHT) {
                                                ChunkValidation.validate(chunk1);
                                            }
                                            if (chunk1 != null) {
                                                context.holder().getItem().set(new ChunkState(chunk1, (ProtoChunk) chunk1, this.status, chunk1 instanceof ImposterProtoChunk));
                                            }
                                        }).thenAccept(__ -> {
                                        });
                            } finally {
                                StepTiming.exitStep(c2mePreviousStep);
                            }
                        }
                    }
            )));
        }
    }

    @Override
    public Completable postUpgradeToThis(ChunkLoadingContext context) {
        return Completable.complete();
    }

    @Override
    public Completable preDowngradeFromThis(ChunkLoadingContext context, Cancellable cancellable) {
        return Completable.complete();
    }

    @Override
    public Completable downgradeFromThis(ChunkLoadingContext context, Cancellable cancellable) {
        return Completable.complete();
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependencies(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        final ChunkAccess chunk = holder.getItem().get().chunk();
        if (chunk == null) return genDeps;
        if (chunk.getStatus().isOrAfter(status)) {
            return relativeToAbsoluteDependencies(holder, loadDeps);
        } else {
            return relativeToAbsoluteDependencies(holder, genDeps);
        }
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependenciesToRemove(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        if (this.toRemove == null) return super.getDependenciesToRemove(holder);
        int curDepLen = getCurDepLen(holder);
        if (curDepLen == this.loadDeps.length) return EMPTY_DEPENDENCIES;
        if (curDepLen == this.genDeps.length) {
            final ChunkAccess chunk = holder.getItem().get().chunk();
            if (chunk == null) return EMPTY_DEPENDENCIES;
            if (!chunk.getStatus().isOrAfter(status)) return EMPTY_DEPENDENCIES;
            return relativeToAbsoluteDependencies(holder, toRemove);
        }
        LOGGER.warn("Suspicious dependencies length for VanillaWorldGenerationDelegate with status {} on holder {}", this.status, holder.getKey());
        return super.getDependenciesToRemove(holder);
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependenciesToAdd(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        if (this.toAdd == null) return super.getDependenciesToAdd(holder);
        int curDepLen = getCurDepLen(holder);
        if (curDepLen == this.loadDeps.length) return EMPTY_DEPENDENCIES;
        if (curDepLen == this.genDeps.length) {
            final ChunkAccess chunk = holder.getItem().get().chunk();
            if (chunk == null) return EMPTY_DEPENDENCIES;
            if (!chunk.getStatus().isOrAfter(status)) return EMPTY_DEPENDENCIES;
            return relativeToAbsoluteDependencies(holder, toAdd);
        }
        LOGGER.warn("Suspicious dependencies length for VanillaWorldGenerationDelegate with status {} on holder {}", this.status, holder.getKey());
        return super.getDependenciesToAdd(holder);
    }

    private int getCurDepLen(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] curDep = holder.getDependencies(this);
        return curDep.length;
    }

    @Override
    public String toString() {
        return this.status.toString();
    }
}
