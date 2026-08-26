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

package com.ishland.c2me.base.mixin.access;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.progress.ChunkProgressListener;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.apache.commons.lang3.mutable.MutableObject;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@Mixin(ChunkMap.class)
public interface IThreadedAnvilChunkStorage {

    @Accessor("level")
    ServerLevel getWorld();

    @Invoker("promoteChunkMap")
    boolean invokeUpdateHolderMap();

    @Invoker("save")
    boolean invokeSave(ChunkAccess chunk);

    @Accessor("mainThreadExecutor")
    BlockableEventLoop<Runnable> getMainThreadExecutor();

    @Accessor("lightEngine")
    ThreadedLevelLightEngine getLightingProvider();

    // 1.21 hands generation a WorldGenContext holding these together. 1.20.1 has no such
    // object -- ChunkStatus.generate takes them as separate arguments -- so the chunk system
    // assembles its own from these.
    @Accessor("generator")
    ChunkGenerator getChunkGenerator();

    @Accessor("structureTemplateManager")
    StructureTemplateManager getStructureTemplateManager();

    @Accessor("tickingGenerated")
    AtomicInteger getTotalChunksLoadedCount();

    /**
     * 1.20.1 has no "send this chunk to everyone tracking it" method -- vanilla sends per
     * player. Callers iterate {@code ChunkMap.getPlayers(pos, false)} and call this for each.
     */
    @Invoker("playerLoadedChunk")
    void invokePlayerLoadedChunk(ServerPlayer player, MutableObject<ClientboundLevelChunkWithLightPacket> packetCache, LevelChunk chunk);

    @Invoker("getPlayers")
    List<ServerPlayer> invokeGetPlayers(ChunkPos pos, boolean onlyOnWatchDistanceEdge);

    @Invoker("getUpdatingChunkIfPresent")
    ChunkHolder invokeGetChunkHolder(long pos);

    @Invoker("onFullChunkStatusChange")
    void invokeOnChunkStatusChange(ChunkPos chunkPos, FullChunkStatus levelType);

    @Accessor("chunkSaveCooldowns")
    Long2LongMap getChunkToNextSaveTimeMs();

    @Accessor("updatingChunkMap")
    Long2ObjectLinkedOpenHashMap<ChunkHolder> getCurrentChunkHolders();

    @Accessor("modified")
    void setChunkHolderListDirty(boolean value);

    @Invoker("readChunk")
    CompletableFuture<Optional<CompoundTag>> invokeGetUpdatedChunkNbt(ChunkPos chunkPos);

    @Accessor("poiManager")
    PoiManager getPointOfInterestStorage();

    @Accessor("progressListener")
    ChunkProgressListener getWorldGenerationProgressListener();

}
