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

import com.google.common.base.Suppliers;
import com.ishland.c2me.base.common.config.LateModStatuses;
import com.ishland.c2me.base.common.config.ModStatuses;
import com.ishland.c2me.base.common.threadstate.ThreadInstrumentation;
import com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkLoadingContext;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkState;
import com.ishland.c2me.rewrites.chunksystem.common.Config;
import com.ishland.c2me.rewrites.chunksystem.common.NewChunkHolderVanillaInterface;
import com.ishland.c2me.rewrites.chunksystem.common.NewChunkStatus;
import com.ishland.c2me.rewrites.chunksystem.common.ducks.WorldChunkExtension;
import com.ishland.c2me.rewrites.chunksystem.common.fapi.LifecycleEventInvoker;
import com.ishland.c2me.rewrites.chunksystem.common.quirks.FlowableFluidUtils;
import com.ishland.c2me.rewrites.chunksystem.common.threadstate.ChunkTaskWork;
import com.ishland.flowsched.scheduler.Cancellable;
import com.ishland.flowsched.scheduler.ItemHolder;
import com.ishland.flowsched.scheduler.KeyStatusPair;
import com.ishland.flowsched.util.Assertions;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import it.unimi.dsi.fastutil.shorts.ShortList;
import it.unimi.dsi.fastutil.shorts.ShortListIterator;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import com.ishland.c2me.rewrites.chunksystem.common.compat.BoundedRegionArray;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.server.level.ChunkHolder;
import com.ishland.c2me.rewrites.chunksystem.common.compat.ChunkGenerationSteps;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.apache.commons.lang3.mutable.MutableObject;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

public class ServerBlockTicking extends NewChunkStatus {

    private static final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] deps;

    static {
        deps = new KeyStatusPair[] {
                new KeyStatusPair<>(new ChunkPos(-1, -1), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(-1, 0), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(-1, 1), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(0, -1), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(0, 1), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(1, -1), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(1, 0), NewChunkStatus.SERVER_ACCESSIBLE),
                new KeyStatusPair<>(new ChunkPos(1, 1), NewChunkStatus.SERVER_ACCESSIBLE),
        };
    }

    public ServerBlockTicking(int ordinal) {
        super(ordinal, ChunkStatus.FULL);
    }

    @Override
    public Completable upgradeToThis(ChunkLoadingContext context, Cancellable cancellable) {
        if (Config.filterFluidPostProcessing) {
            try {
                filterFluidTicks(context);
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
        return Completable
                .fromRunnable(() -> {
                    Assertions.assertTrue(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor().isSameThread());

                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, true))) {
                        final LevelChunk chunk = (LevelChunk) context.holder().getItem().get().chunk();
                        ServerLevel serverWorld = ((IThreadedAnvilChunkStorage) context.tacs()).getWorld();
                        chunk.postProcessGeneration();
                        serverWorld.startTickingChunk(chunk);
                        sendChunkToPlayer(context);
                        ((WorldChunkExtension) chunk).c2me$setBlockTicking(true);
                        ((IThreadedAnvilChunkStorage) context.tacs()).getTotalChunksLoadedCount().incrementAndGet(); // never decremented in vanilla
                        if (LateModStatuses.fabric_lifecycle_events_v1_CHUNK_LEVEL_TYPE_CHANGE) {
                            LifecycleEventInvoker.invokeChunkLevelTypeChange(serverWorld, chunk, FullChunkStatus.FULL, FullChunkStatus.BLOCK_TICKING);
                        }
                    }
                })
                .subscribeOn(Schedulers.from(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor()));
    }

    private static void filterFluidTicks(ChunkLoadingContext context) {
        final LevelChunk chunk = (LevelChunk) context.holder().getItem().get().chunk();
        ChunkPos pos = context.holder().getKey();

        BoundedRegionArray<ChunkHolder> boundedRegionArray = BoundedRegionArray.create(pos.x, pos.z, 1, (x, z) -> context.theChunkSystem().getHolder(new ChunkPos(x, z)).getUserData().get());
        Supplier<WorldGenRegion> chunkRegionSupplier = Suppliers.memoize(() -> new WorldGenRegion(((IThreadedAnvilChunkStorage) context.tacs()).getWorld(), boundedRegionArray.toList(holder -> holder.getLastAvailable()), ChunkStatus.LIGHT, 1));

        int total = 0;
        int eliminated = 0;
        ShortList[] postProcessingLists = chunk.getPostProcessing();
        for (int i = 0; i < postProcessingLists.length; i++) {
            if (postProcessingLists[i] != null) {
                for (ShortListIterator iterator = postProcessingLists[i].iterator(); iterator.hasNext(); ) {
                    Short short_ = iterator.next();
                    BlockPos blockPos = ProtoChunk.unpackOffsetCoordinates(short_, chunk.getSectionYFromSectionIndex(i), chunk.getPos());
                    BlockState blockState = chunk.getBlockState(blockPos);
                    FluidState fluidState = blockState.getFluidState();
                    if (!fluidState.isEmpty() && fluidState.getType() instanceof FlowingFluid) {
                        total ++;
                        if (!FlowableFluidUtils.needsPostProcessing(chunkRegionSupplier.get(), blockPos, blockState, fluidState)) {
                            iterator.remove();
                            eliminated ++;
                        }
                    }
                }
            }
        }

//        if (total > 0) {
//            System.out.println(String.format("Eliminated %d/%d (%.2f%%) post processing fluids in chunk %s", eliminated, total, eliminated / (double) total * 100.0, context.holder().getKey()));
//        }
    }

    /**
     * Sends a chunk to every player watching it.
     *
     * <p>1.21 has one method on ChunkMap for this; 1.20.1 does not -- it inlines the loop at each
     * of its two call sites. The MutableObject is vanilla's packet cache: the chunk packet is
     * built once on first use and reused for the rest of the watchers, so it must be created per
     * send and not per player.
     */
    private static void sendToWatchers(ChunkLoadingContext context, LevelChunk chunk) {
        IThreadedAnvilChunkStorage tacs = (IThreadedAnvilChunkStorage) context.tacs();
        MutableObject<ClientboundLevelChunkWithLightPacket> packetCache = new MutableObject<>();
        for (ServerPlayer player : tacs.invokeGetPlayers(chunk.getPos(), false)) {
            tacs.invokePlayerLoadedChunk(player, packetCache, chunk);
        }
    }

    private static void sendChunkToPlayer(ChunkLoadingContext context) {
        final LevelChunk chunk = (LevelChunk) context.holder().getItem().get().chunk();
        NewChunkHolderVanillaInterface holderVanillaInterface = context.holder().getUserData().get();
        CompletableFuture<?> completableFuturexx = holderVanillaInterface.getPostProcessingFuture();
        if (completableFuturexx.isDone()) {
            sendToWatchers(context, chunk);
        } else {
            completableFuturexx.thenAcceptAsync(v -> sendToWatchers(context, chunk), ((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor());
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
        ServerLevel serverWorld = ((IThreadedAnvilChunkStorage) context.tacs()).getWorld();
        final LevelChunk chunk = (LevelChunk) context.holder().getItem().get().chunk();
        ((WorldChunkExtension) chunk).c2me$setBlockTicking(false);
        if (LateModStatuses.fabric_lifecycle_events_v1_CHUNK_LEVEL_TYPE_CHANGE && LifecycleEventInvoker.needsInvokeChunkLevelTypeChange()) {
            return Completable
                    .fromRunnable(() -> {
                        Assertions.assertTrue(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor().isSameThread());

                        try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, this, false))) {
                            LifecycleEventInvoker.invokeChunkLevelTypeChange(serverWorld, chunk, FullChunkStatus.BLOCK_TICKING, FullChunkStatus.FULL);
                        }
                    })
                    .subscribeOn(Schedulers.from(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor()));
        }
        return Completable.complete();
        // TODO check if syncing is needed
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependencies(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        return relativeToAbsoluteDependencies(holder, deps);
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependenciesToRemove(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        return EMPTY_DEPENDENCIES;
    }

    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependenciesToAdd(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        return EMPTY_DEPENDENCIES;
    }

    @Override
    public String toString() {
        return "Block Ticking";
    }
}
