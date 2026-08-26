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

package com.ishland.c2me.notickvd.mixin;

import com.google.common.collect.ImmutableList;
import com.ishland.c2me.base.common.threadstate.ThreadInstrumentation;
import com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkLoadingContext;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkState;
import com.ishland.c2me.rewrites.chunksystem.common.Config;
import com.ishland.c2me.rewrites.chunksystem.common.NewChunkHolderVanillaInterface;
import com.ishland.c2me.rewrites.chunksystem.common.NewChunkStatus;
import com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessibleChunkSending;
import com.ishland.c2me.rewrites.chunksystem.common.threadstate.ChunkTaskWork;
import com.ishland.flowsched.scheduler.Cancellable;
import com.ishland.flowsched.scheduler.ItemHolder;
import com.ishland.flowsched.scheduler.KeyStatusPair;
import com.ishland.flowsched.util.Assertions;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import it.unimi.dsi.fastutil.shorts.ShortList;
import it.unimi.dsi.fastutil.shorts.ShortListIterator;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import org.apache.commons.lang3.mutable.MutableObject;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import com.ishland.c2me.rewrites.chunksystem.common.compat.BoundedRegionArray;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import com.ishland.c2me.rewrites.chunksystem.common.compat.ChunkGenerationSteps;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

@Mixin(ServerAccessibleChunkSending.class)
public class MixinServerAccessibleChunkSending {

    @Mutable
    @Shadow(remap = false)
    @Final
    private static KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] deps;

    @Inject(method = "<clinit>", at = @At("RETURN"))
    private static void onCLInit(CallbackInfo ci) {
        NewChunkStatus depStatus = NewChunkStatus.fromVanillaStatus(ChunkStatus.LIGHT);
        deps = new KeyStatusPair[]{
                new KeyStatusPair<>(new ChunkPos(-1, -1), depStatus),
                new KeyStatusPair<>(new ChunkPos(-1, 0), depStatus),
                new KeyStatusPair<>(new ChunkPos(-1, 1), depStatus),
                new KeyStatusPair<>(new ChunkPos(0, -1), depStatus),
                new KeyStatusPair<>(new ChunkPos(0, 1), depStatus),
                new KeyStatusPair<>(new ChunkPos(1, -1), depStatus),
                new KeyStatusPair<>(new ChunkPos(1, 0), depStatus),
                new KeyStatusPair<>(new ChunkPos(1, 1), depStatus),
        };
    }

    /**
     * @author ishland
     * @reason do chunk sending
     */
    @Overwrite(remap = false)
    public Completable upgradeToThis(ChunkLoadingContext context, Cancellable cancellable) {
        ArrayList<BlockPos> blocksToRemove = new ArrayList<>();
        if (Config.suppressGhostMushrooms) {
            ServerLevel serverWorld = ((IThreadedAnvilChunkStorage) context.tacs()).getWorld();
            ChunkState state = context.holder().getItem().get();
            ChunkPos chunkPos = context.holder().getKey();

            BoundedRegionArray<ChunkHolder> boundedRegionArray = BoundedRegionArray.create(chunkPos.x, chunkPos.z, 1, (x, z) -> context.theChunkSystem().getHolder(new ChunkPos(x, z)).getUserData().get());
            // 1.20.1's WorldGenRegion takes a flat neighbour list, the status being generated, and
            // the write-radius cutoff, rather than 1.21's region-plus-step pair. Nothing here
            // writes -- the region exists so canPlaceAt has a level to look at -- but the cutoff
            // is still taken from the step rather than picked, so it stays in step with the
            // rest of the port if that table changes.
            WorldGenRegion chunkRegion = new WorldGenRegion(
                    serverWorld,
                    boundedRegionArray.toList(ChunkHolder::getLastAvailable),
                    ChunkStatus.FULL,
                    Math.max(0, ChunkGenerationSteps.GENERATION.get(ChunkStatus.FULL).blockStateWriteRadius()));
            ChunkAccess chunk = state.chunk();

            ShortList[] postProcessingLists = chunk.getPostProcessing();
            for (int i = 0; i < postProcessingLists.length; i++) {
                if (postProcessingLists[i] != null) {
                    for (ShortListIterator iterator = postProcessingLists[i].iterator(); iterator.hasNext(); ) {
                        short short_ = iterator.nextShort();
                        BlockPos blockPos = ProtoChunk.unpackOffsetCoordinates(short_, chunk.getSectionYFromSectionIndex(i), chunkPos);
                        BlockState blockState = chunk.getBlockState(blockPos);

                        if (blockState.getBlock() == Blocks.BROWN_MUSHROOM || blockState.getBlock() == Blocks.RED_MUSHROOM) {
                            if (!blockState.canSurvive(chunkRegion, blockPos)) {
                                blocksToRemove.add(blockPos);
                            }
                        }
                    }
                }
            }
        }
        return Completable
                .fromRunnable(() -> {
                    Assertions.assertTrue(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor().isSameThread());

                    try (var ignored = ThreadInstrumentation.getCurrent().begin(new ChunkTaskWork(context, (ServerAccessibleChunkSending) (Object) this, true))) {
                        if (Config.suppressGhostMushrooms) {
                            ServerLevel serverWorld = ((IThreadedAnvilChunkStorage) context.tacs()).getWorld();
                            ChunkState state = context.holder().getItem().get();
                            ChunkAccess chunk = state.chunk();
                            for (BlockPos blockPos : blocksToRemove) {
                                serverWorld.setBlock(blockPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_INVISIBLE | Block.UPDATE_KNOWN_SHAPE);
                            }
                            for (BlockPos blockPos2 : ImmutableList.copyOf(chunk.getBlockEntitiesPos())) {
                                chunk.getBlockEntity(blockPos2);
                            }
                        }
                        sendChunkToPlayer(context.tacs(), context.holder());
                    }
                })
                .subscribeOn(Schedulers.from(((IThreadedAnvilChunkStorage) context.tacs()).getMainThreadExecutor()));
    }

    @Unique
    private static void sendChunkToPlayer(ChunkMap tacs, ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder) {
        final LevelChunk worldChunk = (LevelChunk) holder.getItem().get().chunk();
        NewChunkHolderVanillaInterface holderVanillaInterface = holder.getUserData().get();
        CompletableFuture<?> completableFuturexx = holderVanillaInterface.getPostProcessingFuture();
        if (completableFuturexx.isDone()) {
            c2me$broadcastChunk(tacs, worldChunk);
        } else {
            completableFuturexx.thenAcceptAsync(v -> c2me$broadcastChunk(tacs, worldChunk),
                    ((IThreadedAnvilChunkStorage) tacs).getMainThreadExecutor());
        }
    }

    /**
     * Sends a chunk to everyone watching it.
     *
     * <p>1.21 has a single sendToPlayers(WorldChunk) for this. 1.20.1 has no such method -- the
     * broadcast is open-coded in ChunkMap as a loop over getPlayers() calling playerLoadedChunk,
     * sharing one MutableObject so the chunk packet is built once and reused for every player.
     * That sharing is the point of the parameter, so it is reproduced rather than dropped.
     */
    @Unique
    private static void c2me$broadcastChunk(ChunkMap tacs, LevelChunk worldChunk) {
        final MutableObject<ClientboundLevelChunkWithLightPacket> packetCache = new MutableObject<>();
        for (ServerPlayer player : ((IThreadedAnvilChunkStorage) tacs).invokeGetPlayers(worldChunk.getPos(), false)) {
            ((IThreadedAnvilChunkStorage) tacs).invokePlayerLoadedChunk(player, packetCache, worldChunk);
        }
    }

}
