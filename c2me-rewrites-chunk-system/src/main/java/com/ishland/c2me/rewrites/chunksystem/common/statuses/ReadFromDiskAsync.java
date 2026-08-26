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

import com.ishland.c2me.base.common.GlobalExecutors;
import com.ishland.c2me.base.common.config.ModStatuses;
import com.ishland.c2me.base.common.registry.SerializerAccess;
import com.ishland.c2me.base.common.scheduler.IVanillaChunkManager;
import com.ishland.c2me.base.common.theinterface.IDirectStorage;
import com.ishland.c2me.base.common.threadstate.ThreadInstrumentation;
import com.ishland.c2me.base.common.util.RxJavaUtils;
import com.ishland.c2me.base.mixin.access.ISerializingRegionBasedStorage;
import com.ishland.c2me.base.mixin.access.IServerLightingProvider;
import com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import com.ishland.c2me.base.mixin.access.IVersionedChunkStorage;
import com.ishland.c2me.base.mixin.access.IWorldChunk;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkLoadingContext;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkState;
import com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.AsyncSerializationManager;
import com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.BlendingInfoUtil;
import com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.ChunkIoMainThreadTaskUtils;
import com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.ProtoChunkExtension;
import com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.SerializingRegionBasedStorageExtension;
import com.ishland.c2me.rewrites.chunksystem.common.ducks.IPOIUnloading;
import com.ishland.c2me.rewrites.chunksystem.common.fapi.LifecycleEventInvoker;
import com.ishland.c2me.rewrites.chunksystem.common.threadstate.ChunkTaskWork;
import com.ishland.flowsched.scheduler.Cancellable;
import com.ishland.flowsched.scheduler.ItemHolder;
import com.ishland.flowsched.scheduler.KeyStatusPair;
import com.ishland.flowsched.util.Assertions;
import io.reactivex.rxjava3.annotations.NonNull;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import it.unimi.dsi.fastutil.Pair;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.nbt.Tag;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public class ReadFromDiskAsync extends ReadFromDisk {

    private static final Logger LOGGER = LoggerFactory.getLogger("ReadFromDiskAsync");

    public ReadFromDiskAsync(int ordinal) {
        super(ordinal);
    }

    @Override
    public Completable upgradeToThis(ChunkLoadingContext context, Cancellable cancellable) {
        final Single<ProtoChunk> single = invokeAsyncLoad(context)
                .retryWhen(RxJavaUtils.retryWithExponentialBackoff(3, 200))
                .cache()
                .onErrorResumeNext(throwable -> {
                    LOGGER.error("Failed to load chunk {} asynchronously, falling back to sync loading", context.holder().getKey(), throwable);
                    return invokeSyncRead(context)
                            .retryWhen(RxJavaUtils.retryWithExponentialBackoff(3, 200, new RuntimeException("Failed to load asynchronously, falling back to sync loading", throwable)));
                });
        return finalizeLoading(context, single);
    }

    protected Single<ProtoChunk> invokeAsyncLoad(ChunkLoadingContext context) {
        return Single.defer(() -> Single.fromCompletionStage(((IThreadedAnvilChunkStorage) context.tacs()).invokeGetUpdatedChunkNbt(context.holder().getKey())))
                .map(nbt -> nbt.filter(nbt2 -> {
                    boolean bl = nbt2.contains("Status", Tag.STRING_TYPE);
                    if (!bl) {
                        LOGGER.error("ChunkAccess file at {} is missing level data, skipping", context.holder().getKey());
                    }

                    return bl;
                }))
                .observeOn(Schedulers.from(((IVanillaChunkManager) context.tacs()).c2me$getSchedulingManager().positionedExecutor(context.holder().getKey().toLong())))
                .map(nbt -> {
                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, true))) {
                        final ReferenceArrayList<Runnable> mainThreadQueue = new ReferenceArrayList<>();
                        if (nbt.isPresent()) {
                            ChunkIoMainThreadTaskUtils.push(mainThreadQueue);
                            try {
                                return Pair.of(mainThreadQueue, ChunkSerializer.deserialize(
                                        ((IThreadedAnvilChunkStorage) context.tacs()).getWorld(),
                                        ((IThreadedAnvilChunkStorage) context.tacs()).getPointOfInterestStorage(),
                                        ((IVersionedChunkStorage) context.tacs()).invokeGetStorageKey(),
                                        context.holder().getKey(),
                                        nbt.get()
                                ));
                            } finally {
                                ChunkIoMainThreadTaskUtils.pop(mainThreadQueue);
                            }
                        } else {
                            return Pair.of(mainThreadQueue, createEmptyProtoChunk(context));
                        }
                    }
                })
                .flatMap(pair -> {
                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, true))) {
                        final ServerLevel world = ((IThreadedAnvilChunkStorage) context.tacs()).getWorld();
                        ProtoChunk protoChunk = pair.right();
                        // blending
                        final ChunkPos pos = context.holder().getKey();
                        protoChunk = protoChunk != null ? protoChunk : new ProtoChunk(pos, UpgradeData.NO_UPGRADE_DATA, world, world.getRegistryManager().get(Registries.BIOME), null);
                        if (protoChunk.getBelowZeroRetrogen() != null || protoChunk.getStatus().getChunkType() == ChunkStatus.ChunkType.PROTOCHUNK) {
                            ProtoChunk finalProtoChunk = protoChunk;
                            return Single.defer(() -> Single.fromCompletionStage(BlendingInfoUtil.getBlendingInfos(((IVersionedChunkStorage) context.tacs()).getWorker(), pos)))
                                    .doOnSuccess(bitSets -> ((ProtoChunkExtension) finalProtoChunk).setBlendingInfo(pos, bitSets))
                                    .map(unused -> pair);
                        } else {
                            return Single.just(pair);
                        }
                    }
                })
                .zipWith(
                        Single.defer(() -> Single.fromCompletionStage(((ISerializingRegionBasedStorage) ((IThreadedAnvilChunkStorage) context.tacs()).getPointOfInterestStorage()).getStorageAccess().read(context.holder().getKey()))),
                        (pair, poiNbt) -> {
                            pair.left().addFirst(() -> ((SerializingRegionBasedStorageExtension) ((IThreadedAnvilChunkStorage) context.tacs()).getPointOfInterestStorage()).update(context.holder().getKey(), poiNbt.orElse(null)));
                            return pair;
                        }
                )
                .observeOn(Schedulers.from(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor()))
                .map(pair -> {
                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, true))) {
                        ChunkIoMainThreadTaskUtils.drainQueue(pair.left());
                    }
                    return pair.right();
                });
    }

    @Override
    public Completable preDowngradeFromThis(ChunkLoadingContext context, Cancellable cancellable) {
        return super.preDowngradeFromThis(context, cancellable);
    }

    @Override
    public Completable downgradeFromThis(ChunkLoadingContext context, Cancellable cancellable) {
        final AtomicBoolean loadedToWorld = new AtomicBoolean(false);
        return Completable
                .defer(() -> {
                    Assertions.assertTrue(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor().isOnThread());
                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, false))) {
                        final ChunkState chunkState = context.holder().getItem().get();
                        ChunkAccess chunk = chunkState.chunk();
                        if (chunk instanceof ImposterProtoChunk protoChunk) chunk = protoChunk.getWrappedChunk();

                        if (chunk instanceof LevelChunk worldChunk) {
                            loadedToWorld.set(((IWorldChunk) worldChunk).isLoadedToWorld());
                            worldChunk.setLoadedToWorld(false);
                        }

                        if ((context.holder().getFlags() & ItemHolder.FLAG_BROKEN) != 0 && chunk instanceof ProtoChunk) { // do not save broken ProtoChunks
                            LOGGER.warn("Not saving partially generated broken chunk {}", context.holder().getKey());
                            return Completable.complete();
                        } else if (chunk instanceof LevelChunk && !chunkState.reachedStatus().isAtLeast(ChunkStatus.FULL)) {
                            // do not save WorldChunks that doesn't reach full status: Vanilla behavior
                            // If saved, block entities will be lost
                            return Completable.complete();
                        } else {
                            return asyncSave(context, chunk);
                        }
                    }
                })
                .observeOn(Schedulers.from(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor()))
                .doOnComplete(() -> {
                    Assertions.assertTrue(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor().isOnThread());
                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, false))) {
                        ChunkAccess chunk = context.holder().getItem().get().chunk();
                        if (chunk instanceof ImposterProtoChunk protoChunk) chunk = protoChunk.getWrappedChunk();

                        if (context.holder().getTargetStatus().ordinal() >= this.ordinal()) { // saving cancelled late
                            if (chunk instanceof LevelChunk worldChunk) {
                                worldChunk.setLoadedToWorld(loadedToWorld.get());
                            }
                            cancellable.cancel();
                            throw new CancellationException();
                        }

                        if (loadedToWorld.get() && chunk instanceof LevelChunk worldChunk) {
                            if (ModStatuses.fabric_lifecycle_events_v1) {
                                LifecycleEventInvoker.invokeChunkUnload(((IThreadedAnvilChunkStorage) context.tacs()).getWorld(), worldChunk);
                            }
                            ((IThreadedAnvilChunkStorage) context.tacs()).getWorld().unloadEntities(worldChunk);
                        }

                        ((IServerLightingProvider) ((IThreadedAnvilChunkStorage) context.tacs()).getLightingProvider()).invokeUpdateChunkStatus(chunk.getPos());
                        ((IThreadedAnvilChunkStorage) context.tacs()).getLightingProvider().tick();
                        ((IThreadedAnvilChunkStorage) context.tacs()).getWorldGenerationProgressListener().setChunkStatus(chunk.getPos(), null);
                        ((IThreadedAnvilChunkStorage) context.tacs()).getChunkToNextSaveTimeMs().remove(chunk.getPos().toLong());

                        ((IPOIUnloading) ((IThreadedAnvilChunkStorage) context.tacs()).getPointOfInterestStorage()).c2me$unloadPoi(context.holder().getKey());

                        context.holder().getItem().set(new ChunkState(null, null, null, false));
                    }
                })
                .doOnError((throwable) -> {
                    try {
                        if ((context.holder().getFlags() & ItemHolder.FLAG_BROKEN) != 0) {
                            LOGGER.warn("Broken chunk {} was unloaded", context.holder().getKey());
                            context.holder().clearFlag(ItemHolder.FLAG_BROKEN);
                        }
                    } catch (Throwable t) {
                        t.printStackTrace();
                    }
                });
    }

    private @NonNull Completable asyncSave(ChunkLoadingContext context, ChunkAccess chunk) {
        ChunkMap tacs = context.tacs();
        ((IThreadedAnvilChunkStorage) tacs).getPointOfInterestStorage().saveChunk(chunk.getPos());
        if (!chunk.needsSaving()) {
            return Completable.complete();
        } else {
            chunk.setNeedsSaving(false);
            ChunkPos chunkPos = chunk.getPos();

            AsyncSerializationManager.Scope scope = new AsyncSerializationManager.Scope(chunk, ((IThreadedAnvilChunkStorage) tacs).getWorld());
            return Single.fromCallable(() -> {
                        try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, false))) {
                            scope.open();
                            AsyncSerializationManager.push(scope);
                            try {
                                return SerializerAccess.getSerializer().serialize(((IThreadedAnvilChunkStorage) tacs).getWorld(), chunk);
                            } finally {
                                AsyncSerializationManager.pop(scope);
                            }
                        }
                    })
                    .subscribeOn(Schedulers.from(GlobalExecutors.prioritizedScheduler.executor(16) /* boost priority as we are serializing an unloaded chunk */))
                    .flatMapCompletable((either) -> {
                        try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, false))) {
                            if (either.left().isPresent()) {
                                tacs.setNbt(chunkPos, either.left().get());
                            } else {
                                ((IDirectStorage) ((IVersionedChunkStorage) tacs).getWorker()).setRawChunkData(chunkPos, either.right().get());
                            }
                            return Completable.complete();
                        }
                    })
                    .onErrorResumeNext(throwable -> {
                        LOGGER.error("Failed to save chunk {},{} asynchronously, falling back to sync saving", chunkPos.x, chunkPos.z, throwable);
                        return Completable
                                .fromRunnable(() -> {
                                    chunk.setNeedsSaving(true);
                                    ((IThreadedAnvilChunkStorage) tacs).invokeSave(chunk);
                                })
                                .subscribeOn(Schedulers.from(((IThreadedAnvilChunkStorage) tacs).getMainThreadExecutor()));
                    });
        }
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependenciesToRemove(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        return EMPTY_DEPENDENCIES;
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependenciesToAdd(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        return EMPTY_DEPENDENCIES;
    }
}
