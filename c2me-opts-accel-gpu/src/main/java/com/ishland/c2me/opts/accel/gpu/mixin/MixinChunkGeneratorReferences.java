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

package com.ishland.c2me.opts.accel.gpu.mixin;

import com.ishland.c2me.opts.accel.gpu.common.Config;
import com.ishland.c2me.opts.accel.gpu.common.GpuColumns;
import com.ishland.c2me.opts.accel.gpu.common.GpuFill;
import com.ishland.c2me.opts.accel.gpu.common.GpuSurface;
import com.ishland.c2me.opts.accel.gpu.runtime.CLFillProgram;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Starts a chunk's block fill with its structure beard as soon as the pieces are known.
 *
 * <p>The structure step's prefetch decides a chunk without a beard, which is right for the
 * height queries and for two chunks in three at the noise step. The other third holds
 * structure pieces, and their noise step used to dispatch a second fill of its own. The
 * references step is the first that knows a chunk's pieces, so the beard is built here and
 * the fill with it is queued two steps ahead.
 *
 * <p>The pieces are gathered the way {@code Beardifier.forStructuresInChunk} gathers them,
 * but from the chunk in hand: vanilla's helper asks the region for the chunk at the
 * references status, which the chunk only reaches once this step has returned, and the
 * region throws for it.
 */
@Mixin(ChunkGenerator.class)
public abstract class MixinChunkGeneratorReferences {

    private static final Logger c2me$LOGGER = LoggerFactory.getLogger("C2ME GPU");
    private static final AtomicLong c2me$reported = new AtomicLong();

    @Inject(method = "createReferences", at = @At("RETURN"))
    private void c2me$fillAheadWithBeard(WorldGenLevel level, StructureManager structureManager,
                                         ChunkAccess chunk, CallbackInfo ci) {
        if (!Config.deviceColumns || !Config.deviceCells) return;
        if (!((Object) this instanceof NoiseBasedChunkGenerator)) return;
        if (!(level instanceof WorldGenRegion region)) return;
        if (GpuFill.rewindFailed) return;
        try {
            ChunkPos pos = chunk.getPos();
            RandomState randomState = region.getLevel().getChunkSource().randomState();
            Beardifier beardifier = c2me$beardFor(region, chunk, pos);
            boolean beard = false;
            if (beardifier != null) {
                // A beard the fill cannot carry leaves the noise step to its own fill, and the
                // surface to its own step.
                if (GpuFill.hasEnhancedPieces(beardifier)) return;
                int[] beardData = new int[CLFillProgram.BEARD_STRIDE];
                long counts = GpuFill.readBeardifier(beardifier, beardData);
                if (counts < 0) return;
                int pieces = (int) (counts >>> 32);
                int junctions = (int) counts;
                if (pieces != 0 || junctions != 0) {
                    GpuColumns.prefetchBeard(randomState, pos.x, pos.z, beardData, pieces, junctions);
                    beard = true;
                }
            }
            // The surface follows the fill the noise step will take, two steps ahead of it.
            if (Config.surface) GpuSurface.prefetch(region, randomState, chunk, beard);
        } catch (Throwable t) {
            // Nothing here may fail the step: the noise step fills the chunk itself.
            if (c2me$reported.getAndIncrement() < 8) {
                c2me$LOGGER.warn("Could not queue the chunk's fill with its beard; the noise step fills it", t);
            }
        }
    }

    /**
     * The chunk's beard from its references: every start they point at that adapts terrain,
     * each piece near the chunk, as vanilla's helper collects them.
     *
     * @return null when the chunk references nothing that adapts terrain
     */
    private static Beardifier c2me$beardFor(WorldGenRegion region, ChunkAccess chunk, ChunkPos pos) {
        Map<Structure, LongSet> references = chunk.getAllReferences();
        if (references.isEmpty()) return null;
        int i = pos.getMinBlockX();
        int j = pos.getMinBlockZ();
        ObjectList<Beardifier.Rigid> rigids = new ObjectArrayList<>(10);
        ObjectList<JigsawJunction> junctions = new ObjectArrayList<>(32);
        for (Map.Entry<Structure, LongSet> entry : references.entrySet()) {
            Structure structure = entry.getKey();
            if (structure.terrainAdaptation() == TerrainAdjustment.NONE) continue;
            LongIterator refs = entry.getValue().iterator();
            while (refs.hasNext()) {
                long packed = refs.nextLong();
                int cx = ChunkPos.getX(packed);
                int cz = ChunkPos.getZ(packed);
                ChunkAccess source = cx == pos.x && cz == pos.z ? chunk
                        : region.getChunk(cx, cz, ChunkStatus.STRUCTURE_STARTS, false);
                if (source == null) continue;
                StructureStart start = source.getStartForStructure(structure);
                if (start == null || !start.isValid()) continue;
                TerrainAdjustment adjustment = start.getStructure().terrainAdaptation();
                for (StructurePiece piece : start.getPieces()) {
                    if (!piece.isCloseToChunk(pos, 12)) continue;
                    if (piece instanceof net.minecraftforge.common.world.PieceBeardifierModifier modifier) {
                        if (modifier.getTerrainAdjustment() != TerrainAdjustment.NONE) {
                            rigids.add(new Beardifier.Rigid(modifier.getBeardifierBox(),
                                    modifier.getTerrainAdjustment(), modifier.getGroundLevelDelta()));
                        }
                    } else if (piece instanceof PoolElementStructurePiece pool) {
                        if (pool.getElement().getProjection() == StructureTemplatePool.Projection.RIGID) {
                            rigids.add(new Beardifier.Rigid(pool.getBoundingBox(), adjustment, pool.getGroundLevelDelta()));
                        }
                        for (JigsawJunction junction : pool.getJunctions()) {
                            int k = junction.getSourceX();
                            int l = junction.getSourceZ();
                            if (k > i - 12 && l > j - 12 && k < i + 15 + 12 && l < j + 15 + 12) {
                                junctions.add(junction);
                            }
                        }
                    } else {
                        rigids.add(new Beardifier.Rigid(piece.getBoundingBox(), adjustment, 0));
                    }
                }
            }
        }
        if (rigids.isEmpty() && junctions.isEmpty()) return null;
        return new Beardifier(rigids.iterator(), junctions.iterator());
    }
}
