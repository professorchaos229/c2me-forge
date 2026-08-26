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

    private static final List<ChunkStatus> CHUNK_STATUSES = ChunkStatus.createOrderedList();
    private static final CompletableFuture<Void> COMPLETED_VOID_FUTURE = CompletableFuture.completedFuture(null);

    private final TheChunkSystem chunkSystem;
    private final ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> newHolder;
    private NewChunkStatus deferredStatus = null;
    private NewChunkStatus loadedDeferredStatus = null;

    public NewChunkHolderVanillaInterface(TheChunkSystem chunkSystem, ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> newHolder, LevelHeightAccessor world, LevelLightEngine lightingProvider, ChunkHolder.PlayerProvider playersWatchingChunkProvider) {
        super(newHolder.getKey(), ChunkLevel.INACCESSIBLE, world, lightingProvider, (pos1, levelGetter, targetLevel, levelSetter) -> {}, playersWatchingChunkProvider);
        this.chunkSystem = chunkSystem;
        this.newHolder = newHolder;
    }

    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> wrapOptionalChunkFuture(CompletableFuture<?> future) {
        if (future.isDone()) {
            if (future.isCompletedExceptionally()) {
                Throwable throwable = future.exceptionNow();
                while (throwable instanceof CompletionException) {
                    throwable = throwable.getCause();
                }
                if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                    return ChunkHolder.UNLOADED_FUTURE;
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
                return ChunkHolder.UNLOADED;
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
                Throwable throwable = future.exceptionNow();
                while (throwable instanceof CompletionException) {
                    throwable = throwable.getCause();
                }
                if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                    return ChunkHolder.UNLOADED_FUTURE;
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
                return ChunkHolder.UNLOADED;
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
                Throwable throwable = future.exceptionNow();
                while (throwable instanceof CompletionException) {
                    throwable = throwable.getCause();
                }
                if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                    return ChunkHolder.UNLOADED_WORLD_CHUNK_FUTURE;
                } else {
                    return (CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>>) future; // it's fine to cast here
                }
            } else {
                final ChunkAccess chunk = this.newHolder.getItem().get().chunk();
                if (chunk instanceof LevelChunk worldChunk) {
                    return CompletableFuture.completedFuture(Either.left(worldChunk));
                } else {
                    return ChunkHolder.UNLOADED_WORLD_CHUNK_FUTURE; // might have unloaded at this point
                }
            }
        }
        return future.handle((unused, throwable) -> {
            while (throwable instanceof CompletionException) {
                throwable = throwable.getCause();
            }
            if (throwable == ItemHolder.UNLOADED_EXCEPTION) {
                return ChunkHolder.UNLOADED_WORLD_CHUNK;
            } else if (throwable != null) {
                SneakyThrow.sneaky(throwable);
                return null;
            } else {
                final ChunkAccess chunk = this.newHolder.getItem().get().chunk();
                if (chunk instanceof LevelChunk worldChunk) {
                    return Either.left(worldChunk);
                } else {
                    return ChunkHolder.UNLOADED_WORLD_CHUNK; // might have unloaded at this point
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
    public CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> load(ChunkStatus requestedStatus, ChunkMap chunkLoadingManager) {
        NewChunkStatus status = NewChunkStatus.fromVanillaStatus(requestedStatus);
        triggerDeferredLoad(status);
        final CompletableFuture<Void> futureForStatus = this.newHolder.getFutureForStatus0(status);
        return requestedStatus == ChunkStatus.FULL ? wrapOptionalChunkFuture(futureForStatus) : wrapOptionalChunkProtoFuture(futureForStatus);
    }

    @Override
    public CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getTickingFuture() {
        synchronized (this.newHolder) {
            return wrapOptionalWorldChunkFuture(this.newHolder.getFutureForStatus0(NewChunkStatus.BLOCK_TICKING));
        }
    }

    @Override
    public CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getEntityTickingFuture() {
        synchronized (this.newHolder) {
            return wrapOptionalWorldChunkFuture(this.newHolder.getFutureForStatus0(NewChunkStatus.ENTITY_TICKING));
        }
    }

    @Override
    public CompletableFuture<Either<LevelChunk, ChunkHolder.ChunkLoadingFailure>> getAccessibleFuture() {
        synchronized (this.newHolder) {
            return wrapOptionalWorldChunkFuture(this.newHolder.getFutureForStatus0(NewChunkStatus.SERVER_ACCESSIBLE));
        }
    }

    @Nullable
    @Override
    public LevelChunk getWorldChunk() {
        return this.getTickingFuture().getNow(UNLOADED_WORLD_CHUNK).orElse(null); // TODO
    }

    @Override
    public CompletableFuture<?> getPostProcessingFuture() {
        return super.getPostProcessingFuture(); // use vanilla impl
    }

    @Nullable
    @Override
    public LevelChunk getPostProcessedChunk() {
        return super.getPostProcessedChunk(); // use vanilla impl
    }

    @Override
    public CompletableFuture<?> getSavingFuture() {
        synchronized (this.newHolder) {
            if (this.newHolder.isOpen()) {
                return this.newHolder.getOpFuture(); // already safe to use as the implementation creates a new future
            } else {
                return COMPLETED_VOID_FUTURE;
            }
        }
    }

    @Override
    public void markForBlockUpdate(BlockPos pos) {
        super.markForBlockUpdate(pos); // use vanilla impl
    }

    @Override
    public void markForLightUpdate(LightLayer lightType, int y) {
        super.markForLightUpdate(lightType, y); // use vanilla impl
    }

    @Override
    public void flushUpdates(LevelChunk chunk) {
        super.flushUpdates(chunk); // use vanilla impl
    }

    @Override
    public void combinePostProcessingFuture(CompletableFuture<?> postProcessingFuture) {
        super.combinePostProcessingFuture(postProcessingFuture); // use vanilla impl
    }

    @Override
    public FullChunkStatus getLevelType() {
        return ChunkLevel.getType(this.getLevel());
    }

    @Override
    public ChunkPos getPos() {
        return this.newHolder.getKey();
    }

    @Override
    public int getLevel() {
        return ((NewChunkStatus) this.newHolder.getTargetStatus()).toVanillaLevel();
    }

    @Override
    public int getCompletedLevel() {
        return ((NewChunkStatus) this.newHolder.getStatus()).toVanillaLevel();
    }

    @Override
    public void setLevel(int level) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void updateFutures(ChunkMap chunkStorage, Executor executor) {
        // no-op
    }

    @Override
    public boolean isAccessible() {
        return this.newHolder.getStatus().ordinal() >= NewChunkStatus.SERVER_ACCESSIBLE.ordinal();
    }

    @Override
    public boolean isSavable() {
        return this.getRefCount() == 0 && this.getSavingFuture().isDone();
    }

    @Override
    public void updateAccessibleStatus() {
        // no-op
    }

    @Override
    protected void updateStatus(ChunkMap chunkLoadingManager) {
        // no-op
    }

    @Override
    public void replaceWith(ImposterProtoChunk chunk) {
        // no-op
    }

    @Override
    public List<Pair<ChunkStatus, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>>> enumerateFutures() {
        List<Pair<ChunkStatus, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>>> list = new ArrayList<>();

        for (final ChunkStatus status : CHUNK_STATUSES) {
            final CompletableFuture<Void> futureForStatus = this.newHolder.getFutureForStatus0(NewChunkStatus.fromVanillaStatus(status));
            list.add(Pair.of(status, status == ChunkStatus.FULL ? wrapOptionalChunkFuture(futureForStatus) : wrapOptionalChunkProtoFuture(futureForStatus)));
        }

        return list;
    }

    @Override
    public void incrementRefCount() {
        super.incrementRefCount(); // use vanilla impl
    }

    @Override
    public void decrementRefCount() {
        super.decrementRefCount(); // use vanilla impl
    }

    @Override
    public int getRefCount() {
        return super.getRefCount(); // use vanilla impl
    }

    @Nullable
    @Override
    public ChunkAccess getUncheckedOrNull(ChunkStatus requestedStatus) {
        return this.newHolder.getStatus().ordinal() >= NewChunkStatus.fromVanillaStatus(requestedStatus).ordinal()
                ? this.newHolder.getItem().get().chunk() : null;
    }

    @Nullable
    @Override
    public ChunkAccess getOrNull(ChunkStatus requestedStatus) {
        return this.newHolder.getTargetStatus().ordinal() >= NewChunkStatus.fromVanillaStatus(requestedStatus).ordinal()
                ? this.getUncheckedOrNull(requestedStatus) : null;
    }

    @Nullable
    @Override
    public ChunkAccess getLatest() {
        return this.newHolder.getItem().get().chunk();
    }

    @Nullable
    @Override
    public ChunkStatus getActualStatus() {
        final ChunkAccess chunk = this.getLatest();
        return chunk != null ? chunk.getStatus() : null;
    }

    @Nullable
    @Override
    public ChunkStatus getLatestStatus() {
        return ((NewChunkStatus) this.newHolder.getStatus()).getEffectiveVanillaStatus();
    }

    @Override
    protected void combineSavingFuture(CompletableFuture<?> completableFuture) {
        this.newHolder.submitOp(completableFuture.thenAccept(o -> {}));
    }

    @Override
    protected void setCompletedLevel(int level) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> generate(ChunkGenerationStep step, ChunkMap chunkLoadingManager, BoundedRegionArray<ChunkHolder> chunks) {
        throw new UnsupportedOperationException();
    }



    @Override
    protected CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> getOrCreateFuture(ChunkStatus status) {
        NewChunkStatus status1 = NewChunkStatus.fromVanillaStatus(status);
        triggerDeferredLoad(status1);
        final CompletableFuture<Void> futureForStatus = this.newHolder.getFutureForStatus0(status1);
        return status == ChunkStatus.FULL ? this.wrapOptionalChunkFuture(futureForStatus) : this.wrapOptionalChunkProtoFuture(futureForStatus);
    }

    @Override
    protected void unload(@Nullable ChunkStatus from, ChunkStatus to) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void unload(int statusIndex, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> previousFuture) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void completeChunkFuture(ChunkStatus status, ChunkAccess chunk) {
        throw new UnsupportedOperationException();
    }

    @Nullable
    @Override
    protected ChunkStatus getMaxPendingStatus(@Nullable ChunkStatus checkUpperBound) {
        throw new UnsupportedOperationException(); // TODO
    }

    @Override
    protected boolean progressStatus(ChunkStatus nextStatus) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected boolean cannotBeLoaded(ChunkStatus status) {
        ChunkStatus chunkStatus = ((NewChunkStatus) this.newHolder.getTargetStatus()).getEffectiveVanillaStatus();
        return chunkStatus == null || status.isLaterThan(chunkStatus);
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
