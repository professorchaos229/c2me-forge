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

package com.ishland.c2me.rewrites.chunksystem.common;

import com.ishland.c2me.base.common.theinterface.IFastChunkHolder;
import com.ishland.c2me.base.common.util.SneakyThrow;
import com.ishland.flowsched.scheduler.ItemHolder;
import com.ishland.flowsched.scheduler.ItemTicket;
import com.ishland.flowsched.util.Assertions;
import com.mojang.datafixers.util.Pair;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ChunkLevel;
import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkMap;
import com.ishland.c2me.rewrites.chunksystem.common.compat.BoundedRegionArray;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import com.ishland.c2me.rewrites.chunksystem.common.compat.ChunkGenerationStep;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

public class NewChunkHolderVanillaInterface extends ChunkHolder implements IFastChunkHolder {

    private static final List<ChunkStatus> CHUNK_STATUSES = ChunkStatus.getStatusList();
    private static final CompletableFuture<Void> COMPLETED_VOID_FUTURE = CompletableFuture.completedFuture(null);

    private final TheChunkSystem chunkSystem;
    private final ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> newHolder;
    private NewChunkStatus deferredStatus = null;
    private final Object saveFutureLock = new Object();
    private ChunkAccess lastSaveChunk = null;
    private CompletableFuture<ChunkAccess> lastSaveFuture = null;
    private NewChunkStatus loadedDeferredStatus = null;

    public NewChunkHolderVanillaInterface(TheChunkSystem chunkSystem, ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> newHolder, LevelHeightAccessor world, LevelLightEngine lightingProvider, ChunkHolder.PlayerProvider playersWatchingChunkProvider) {
        super(newHolder.getKey(), ChunkLevel.MAX_LEVEL, world, lightingProvider, (pos1, levelGetter, targetLevel, levelSetter) -> {}, playersWatchingChunkProvider);
        this.chunkSystem = chunkSystem;
        this.newHolder = newHolder;
    }

    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> wrapOptionalChunkFuture(CompletableFuture<?> future) {
        if (future.isDone()) {
            if (future.isCompletedExceptionally()) {
                Throwable throwable = future.handle((ignored, thrown) -> thrown).getNow(null);
                while (throwable instanceof CompletionException) {
                    throwable = throwable.getCause();
                }
                if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                    return ChunkHolder.UNLOADED_CHUNK_FUTURE;
                } else {
                    return (CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>) future; // it's fine to cast here
                }
            } else {
                return CompletableFuture.completedFuture(Either.left(this.newHolder.getItem().get().chunk()));
            }
        }
        return future.handle((unused, throwable) -> {
            while (throwable instanceof CompletionException) {
                throwable = throwable.getCause();
            }
            if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                return ChunkHolder.UNLOADED_CHUNK;
            } else if (throwable != null) {
                SneakyThrow.sneaky(throwable);
                return null;
            } else {
                return Either.left(this.newHolder.getItem().get().chunk());
            }
        });
    }

    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> wrapOptionalChunkProtoFuture(CompletableFuture<?> future) {
        if (future.isDone()) {
            if (future.isCompletedExceptionally()) {
                Throwable throwable = future.handle((ignored, thrown) -> thrown).getNow(null);
                while (throwable instanceof CompletionException) {
                    throwable = throwable.getCause();
                }
                if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                    return ChunkHolder.UNLOADED_CHUNK_FUTURE;
                } else {
                    return (CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>) future; // it's fine to cast here
                }
            } else {
                return CompletableFuture.completedFuture(Either.left(this.newHolder.getItem().get().protoChunk()));
            }
        }
        return future.handle((unused, throwable) -> {
            while (throwable instanceof CompletionException) {
                throwable = throwable.getCause();
            }
            if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                return ChunkHolder.UNLOADED_CHUNK;
            } else if (throwable != null) {
                SneakyThrow.sneaky(throwable);
                return null;
            } else {
                return Either.left(this.newHolder.getItem().get().protoChunk());
            }
        });
    }

    private CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> wrapOptionalWorldChunkFuture(CompletableFuture<?> future) {
        if (future.isDone()) {
            if (future.isCompletedExceptionally()) {
                Throwable throwable = future.handle((ignored, thrown) -> thrown).getNow(null);
                while (throwable instanceof CompletionException) {
                    throwable = throwable.getCause();
                }
                if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                    return CompletableFuture.completedFuture(ChunkHolder.UNLOADED_LEVEL_CHUNK);
                } else {
                    return (CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>>) future; // it's fine to cast here
                }
            } else {
                final ChunkAccess chunk = this.newHolder.getItem().get().chunk();
                if (chunk instanceof LevelChunk worldChunk) {
                    return CompletableFuture.completedFuture(Either.left(worldChunk));
                } else {
                    return CompletableFuture.completedFuture(ChunkHolder.UNLOADED_LEVEL_CHUNK); // might have unloaded at this point
                }
            }
        }
        return future.handle((unused, throwable) -> {
            while (throwable instanceof CompletionException) {
                throwable = throwable.getCause();
            }
            if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                return ChunkHolder.UNLOADED_LEVEL_CHUNK;
            } else if (throwable != null) {
                SneakyThrow.sneaky(throwable);
                return null;
            } else {
                final ChunkAccess chunk = this.newHolder.getItem().get().chunk();
                if (chunk instanceof LevelChunk worldChunk) {
                    return Either.left(worldChunk);
                } else {
                    return ChunkHolder.UNLOADED_LEVEL_CHUNK; // might have unloaded at this point
                }
            }
        });
    }

    /**
     * @apiNote it is the caller's responsibility to ensure the holder is kept loaded
     */
    public void updateDeferredStatus(NewChunkStatus status) {
        synchronized (this) {
            if (this.deferredStatus == status) return;
            if (this.deferredStatus == null) { // && status != null
                Assertions.assertTrue(this.loadedDeferredStatus == null);
                this.deferredStatus = status;
                return;
            }
            if (status == null) { // && this.deferredStatus != null
                if (this.loadedDeferredStatus != null) {
                    ChunkPos pos1 = this.getPos();
                    this.chunkSystem.removeTicket(pos1, TicketTypeExtension.VANILLA_DEFERRED_LOAD, pos1, this.loadedDeferredStatus);
                    this.loadedDeferredStatus = null;
                }
                this.deferredStatus = status;
            }
            // both nonnull and different
            if (this.loadedDeferredStatus != null && this.loadedDeferredStatus.ordinal() > status.ordinal()) {
                ChunkPos pos1 = this.getPos();
                if (status.getPrev() != null) { // don't add unloaded tickets
                    ItemTicket ticket = new ItemTicket(TicketTypeExtension.VANILLA_DEFERRED_LOAD, pos1, null);
                    this.chunkSystem.addTicket0(
                            pos1,
                            status, ticket
                    );
                    this.chunkSystem.removeTicket0(
                            pos1,
                            this.loadedDeferredStatus, ticket
                    );
                    this.loadedDeferredStatus = status;
                } else {
                    this.chunkSystem.removeTicket(pos1, TicketTypeExtension.VANILLA_DEFERRED_LOAD, pos1, this.loadedDeferredStatus);
                    this.loadedDeferredStatus = null;
                }
            }
            this.deferredStatus = status;
        }
    }

    public void triggerDeferredLoad(NewChunkStatus requestedStatus) {
        if (Config.useLegacyScheduling) return;
        synchronized (this) {
            if (this.loadedDeferredStatus != null && this.loadedDeferredStatus.ordinal() >= requestedStatus.ordinal()) {
                return; // nothing to do
            }
            if (this.deferredStatus == null || this.deferredStatus.ordinal() < requestedStatus.ordinal()) {
                return; // not deferred
            }
            // the holder should be valid here
            NewChunkStatus ticketToDiscard = this.loadedDeferredStatus;
            ChunkPos pos1 = this.getPos();
            if (ticketToDiscard != null) {
                ItemTicket ticket = new ItemTicket(TicketTypeExtension.VANILLA_DEFERRED_LOAD, pos1, null);
                this.chunkSystem.addTicket0(
                        pos1,
                        requestedStatus, ticket
                );
                this.chunkSystem.removeTicket0(
                        pos1,
                        ticketToDiscard, ticket
                );
            } else {
                ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder1 = this.chunkSystem.addTicket(pos1, TicketTypeExtension.VANILLA_DEFERRED_LOAD, pos1, requestedStatus, null);
                Assertions.assertTrue(holder1 == this.newHolder);
            }
            this.loadedDeferredStatus = requestedStatus;
        }
    }

    @Override
    public CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> getOrScheduleFuture(ChunkStatus requestedStatus, ChunkMap chunkLoadingManager) {
        NewChunkStatus status = NewChunkStatus.fromVanillaStatus(requestedStatus);
        triggerDeferredLoad(status);
        final CompletableFuture<Void> futureForStatus = this.newHolder.getFutureForStatus0(status);
        return requestedStatus == ChunkStatus.FULL ? wrapOptionalChunkFuture(futureForStatus) : wrapOptionalChunkProtoFuture(futureForStatus);
    }

    @Override
    public CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getTickingChunkFuture() {
        synchronized (this.newHolder) {
            return wrapOptionalWorldChunkFuture(this.newHolder.getFutureForStatus0(NewChunkStatus.BLOCK_TICKING));
        }
    }

    @Override
    public CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getEntityTickingChunkFuture() {
        synchronized (this.newHolder) {
            return wrapOptionalWorldChunkFuture(this.newHolder.getFutureForStatus0(NewChunkStatus.ENTITY_TICKING));
        }
    }

    @Override
    public CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getFullChunkFuture() {
        synchronized (this.newHolder) {
            return wrapOptionalWorldChunkFuture(this.newHolder.getFutureForStatus0(NewChunkStatus.SERVER_ACCESSIBLE));
        }
    }

    @Nullable
    @Override
    public LevelChunk getTickingChunk() {
        return this.getTickingChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).left().orElse(null); // TODO
    }

    /**
     * The gate that must close before a chunk is sent to players.
     *
     * <p>1.21 has a post-processing stage with a future of its own, which is what upstream waits
     * on here. 1.20.1 has no such future because it has no such stage: post-processing runs
     * inside the proto-to-full transition, so the full-chunk future is the same guarantee -- when
     * it completes, the chunk has been post-processed. Not an @Override for that reason; the
     * method exists so the call site reads as upstream wrote it.
     */
    public CompletableFuture<?> getPostProcessingFuture() {
        return this.getFullChunkFuture();
    }

    @Nullable
    public LevelChunk getPostProcessedChunk() {
        return this.getFullChunk();
    }


    @Override
    public void blockChanged(BlockPos pos) {
        super.blockChanged(pos); // use vanilla impl
    }

    @Override
    public void sectionLightChanged(LightLayer lightType, int y) {
        super.sectionLightChanged(lightType, y); // use vanilla impl
    }

    @Override
    public void broadcastChanges(LevelChunk chunk) {
        super.broadcastChanges(chunk); // use vanilla impl
    }


    @Override
    public FullChunkStatus getFullStatus() {
        return ChunkLevel.fullStatus(this.getTicketLevel());
    }

    @Override
    public ChunkPos getPos() {
        return this.newHolder.getKey();
    }

    @Override
    public int getTicketLevel() {
        return ((NewChunkStatus) this.newHolder.getTargetStatus()).toVanillaLevel();
    }

    @Override
    public int getQueueLevel() {
        return ((NewChunkStatus) this.newHolder.getStatus()).toVanillaLevel();
    }

    @Override
    public void setTicketLevel(int level) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void updateFutures(ChunkMap chunkStorage, Executor executor) {
        // no-op
    }

    @Override
    public boolean wasAccessibleSinceLastSave() {
        return this.newHolder.getStatus().ordinal() >= NewChunkStatus.SERVER_ACCESSIBLE.ordinal();
    }

    /**
     * The chunk vanilla should write, taken from the new system rather than vanilla's field.
     *
     * <p>Upstream's 1.21 counterpart is {@code AbstractChunkHolder.getLatest()}; 1.20.1 has no
     * such accessor, and every vanilla save path reads this method instead --
     * {@code ChunkMap.saveAllChunks} joins it and drops anything that is not an ImposterProtoChunk
     * or a LevelChunk, and the per-tick {@code saveChunkIfNeeded} does the same.
     *
     * <p>Without this override those filters see the completed-null future the field is
     * initialised to and quietly discard every chunk. Nothing throws, `save-all flush` still
     * answers "Saved the game", and the region files stay zero bytes while entities and POI --
     * which the new system writes on its own path -- save normally. Terrain is regenerated from
     * the seed on the next boot, so even the world looks intact until something in the pack
     * generates differently than it did the first time.
     *
     * <p>The vanilla periodic save is left to run rather than suppressed, matching upstream:
     * both it and the new system's own save go through the same IOWorker, which orders writes per
     * chunk position.
     *
     * <p>The future is cached per chunk instance rather than built on each call, and that is
     * load-bearing rather than an optimisation. {@code ChunkMap.saveAllChunks(true)} reads it
     * twice and compares the two by identity:
     *
     * <pre>do { f = holder.getChunkToSave(); ... } while (f != holder.getChunkToSave());</pre>
     *
     * <p>which is how vanilla notices the chunk was replaced underneath it mid-save. Returning a
     * fresh CompletableFuture each call makes that condition permanently true, and the server
     * thread spins there forever -- `save-all flush` never returns, the tick loop reports
     * hundreds of seconds behind, and nothing is logged because nothing has failed. It only
     * shows while chunks are still resident, so an ordinary shutdown, which unloads everything
     * first and leaves the list empty, misses it entirely.
     */
    @Override
    public CompletableFuture<ChunkAccess> getChunkToSave() {
        final ChunkState state = this.newHolder.getItem().get();
        final ChunkAccess chunk = state != null ? state.chunk() : null;
        synchronized (this.saveFutureLock) {
            if (this.lastSaveFuture == null || this.lastSaveChunk != chunk) {
                this.lastSaveChunk = chunk;
                this.lastSaveFuture = CompletableFuture.completedFuture(chunk);
            }
            return this.lastSaveFuture;
        }
    }


    @Override
    public void refreshAccessibility() {
        // no-op
    }


    @Override
    public void replaceProtoChunk(ImposterProtoChunk chunk) {
        // no-op
    }

    @Override
    public List<Pair<ChunkStatus, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>>> getAllFutures() {
        List<Pair<ChunkStatus, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>>> list = new ArrayList<>();

        for (final ChunkStatus status : CHUNK_STATUSES) {
            final CompletableFuture<Void> futureForStatus = this.newHolder.getFutureForStatus0(NewChunkStatus.fromVanillaStatus(status));
            list.add(Pair.of(status, status == ChunkStatus.FULL ? wrapOptionalChunkFuture(futureForStatus) : wrapOptionalChunkProtoFuture(futureForStatus)));
        }

        return list;
    }




    @Nullable
    public ChunkAccess getUncheckedOrNull(ChunkStatus requestedStatus) {
        return this.newHolder.getStatus().ordinal() >= NewChunkStatus.fromVanillaStatus(requestedStatus).ordinal()
                ? this.newHolder.getItem().get().chunk() : null;
    }

    @Nullable
    public ChunkAccess getOrNull(ChunkStatus requestedStatus) {
        return this.newHolder.getTargetStatus().ordinal() >= NewChunkStatus.fromVanillaStatus(requestedStatus).ordinal()
                ? this.getUncheckedOrNull(requestedStatus) : null;
    }

    @Nullable
    @Override
    public ChunkAccess getLastAvailable() {
        return this.newHolder.getItem().get().chunk();
    }

    @Nullable
    public ChunkStatus getActualStatus() {
        final ChunkAccess chunk = this.getLastAvailable();
        return chunk != null ? chunk.getStatus() : null;
    }

    @Nullable
    @Override
    public ChunkStatus getLastAvailableStatus() {
        return ((NewChunkStatus) this.newHolder.getStatus()).getEffectiveVanillaStatus();
    }

    protected void combineSavingFuture(CompletableFuture<?> completableFuture) {
        this.newHolder.submitOp(completableFuture.thenAccept(o -> {}));
    }





    @Override
    public CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> getFutureIfPresentUnchecked(ChunkStatus status) {
        NewChunkStatus status1 = NewChunkStatus.fromVanillaStatus(status);
        triggerDeferredLoad(status1);
        final CompletableFuture<Void> futureForStatus = this.newHolder.getFutureForStatus0(status1);
        return status == ChunkStatus.FULL ? this.wrapOptionalChunkFuture(futureForStatus) : this.wrapOptionalChunkProtoFuture(futureForStatus);
    }






    protected boolean cannotBeLoaded(ChunkStatus status) {
        ChunkStatus chunkStatus = ((NewChunkStatus) this.newHolder.getTargetStatus()).getEffectiveVanillaStatus();
        return chunkStatus == null || status.getIndex() > chunkStatus.getIndex();
    }

    @Override
    public LevelChunk c2me$immediateWorldChunk() {
        final ChunkAccess chunk = this.newHolder.getItem().get().chunk();
        if (chunk instanceof LevelChunk worldChunk) {
            return worldChunk;
        } else {
            return null;
        }
    }

    public ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> getBackingHolder() {
        return this.newHolder;
    }
}
