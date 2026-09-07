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

package com.ishland.c2me.opts.worldgen.vanilla.common;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.ReplaceSphereConfiguration;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The stone-patch feature writing straight into the sections it fills.
 *
 * <p>{@code ReplaceBlobsFeature} swaps one solid block for another inside a Manhattan ball --
 * this pack's terrain mod uses it heavily -- and its cost is not the shape but the writing: two
 * thirds of its samples are in the chunk's write path, a third of that in the heightmap loop
 * that walks an {@code EnumSet} of the four heightmap types for every block. None of that work
 * can change anything when the block going in matches the block coming out in the two respects
 * a write is bookkept by: what the heightmaps consider solid, and what the light engine
 * considers opaque or emitting.
 *
 * <p>So the pair of states is classified once per blob, and if they agree the blocks are written
 * through the section -- as the ore feature already does -- with the heightmaps, the light checks
 * and the post-processing marks skipped. If they disagree in any respect the blob is left to
 * vanilla. The positions, the radii, the random draws and the order are vanilla's either way,
 * so this is not an approximation: with the same seed it produces the same world.
 */
public final class FastBlobs {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME");

    private static final AtomicLong blobs = new AtomicLong();
    private static final AtomicLong declined = new AtomicLong();
    private static final AtomicLong placedBlocks = new AtomicLong();

    private FastBlobs() {
    }

    public static String describe() {
        if (blobs.get() + declined.get() == 0) return "";
        return String.format("; stone patches: %d written by section, %d left to vanilla, %d blocks placed",
                blobs.get(), declined.get(), placedBlocks.get());
    }

    /**
     * @return the feature's result, or null when this blob is not one to write this way
     */
    public static Boolean place(FeaturePlaceContext<ReplaceSphereConfiguration> context) {
        ReplaceSphereConfiguration config = context.config();
        BlockState target = config.targetState;
        BlockState replacement = config.replaceState;
        if (!interchangeable(target, replacement)) {
            declined.incrementAndGet();
            return null;
        }
        if (!(context.level() instanceof WorldGenRegion region)) {
            declined.incrementAndGet();
            return null;
        }
        RandomSource random = context.random();
        Block targetBlock = target.getBlock();

        BlockPos.MutableBlockPos cursor = context.origin().mutable()
                .clamp(Direction.Axis.Y, region.getMinBuildHeight() + 1, region.getMaxBuildHeight() - 1);
        BlockPos found = findTarget(region, cursor, targetBlock);
        if (found != null && (replacement.hasPostProcess(region, found) || target.hasPostProcess(region, found))) {
            declined.incrementAndGet();
            return null;
        }
        if (found == null) {
            blobs.incrementAndGet();
            return Boolean.FALSE;
        }

        IntProvider radius = config.radius();
        int rx = radius.sample(random);
        int ry = radius.sample(random);
        int rz = radius.sample(random);
        int limit = Math.max(rx, Math.max(ry, rz));

        ChunkPos centre = region.getCenter();
        int minChunkX = centre.x - 1;
        int maxChunkX = centre.x + 1;
        int minChunkZ = centre.z - 1;
        int maxChunkZ = centre.z + 1;
        int minY = region.getMinBuildHeight();
        int maxY = region.getMaxBuildHeight();

        ChunkAccess chunk = null;
        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        LevelChunkSection section = null;
        int sectionY = Integer.MIN_VALUE;

        int placed = 0;
        for (BlockPos pos : BlockPos.withinManhattan(found, rx, ry, rz)) {
            if (pos.distManhattan(found) > limit) break;
            int x = pos.getX();
            int y = pos.getY();
            int z = pos.getZ();
            if (y < minY || y >= maxY) continue;
            int cx = x >> 4;
            int cz = z >> 4;
            if (cx < minChunkX || cx > maxChunkX || cz < minChunkZ || cz > maxChunkZ) continue;
            if (cx != chunkX || cz != chunkZ) {
                chunk = region.getChunk(cx, cz);
                chunkX = cx;
                chunkZ = cz;
                section = null;
                sectionY = Integer.MIN_VALUE;
            }
            int sy = y >> 4;
            if (sy != sectionY || section == null) {
                int index = chunk.getSectionIndex(y);
                if (index < 0 || index >= chunk.getSections().length) continue;
                section = chunk.getSection(index);
                sectionY = sy;
            }
            int lx = x & 15;
            int ly = y & 15;
            int lz = z & 15;
            if (!section.getBlockState(lx, ly, lz).is(targetBlock)) continue;
            section.setBlockState(lx, ly, lz, replacement, false);
            placed++;
        }
        long done = blobs.incrementAndGet();
        placedBlocks.addAndGet(placed);
        if (done % 20_000 == 0) LOGGER.info("{}", describe().substring(2));
        return placed > 0;
    }

    /** Vanilla's {@code findTarget}, reading through the chunk rather than the region. */
    private static BlockPos findTarget(WorldGenRegion region, BlockPos.MutableBlockPos cursor, Block target) {
        while (cursor.getY() > region.getMinBuildHeight() + 1) {
            if (region.getBlockState(cursor).is(target)) return cursor.immutable();
            cursor.move(Direction.DOWN);
        }
        return null;
    }

    /**
     * Whether writing {@code replacement} over {@code target} can change any of the bookkeeping
     * a chunk write maintains: the four heightmaps, the light engine's view of the block, and
     * whether the block asks to be revisited after generation.
     */
    private static boolean interchangeable(BlockState target, BlockState replacement) {
        if (target == replacement) return false;
        if (target.isAir() != replacement.isAir()) return false;
        if (target.getLightEmission() != replacement.getLightEmission()) return false;
        if (target.canOcclude() != replacement.canOcclude()) return false;
        if (target.useShapeForLightOcclusion() || replacement.useShapeForLightOcclusion()) return false;
        if (replacement.hasBlockEntity() || target.hasBlockEntity()) return false;
        if (!target.getFluidState().isEmpty() || !replacement.getFluidState().isEmpty()) return false;
        if (net.minecraft.world.entity.ai.village.poi.PoiTypes.forState(target).isPresent()
                || net.minecraft.world.entity.ai.village.poi.PoiTypes.forState(replacement).isPresent()) {
            return false;
        }
        for (Heightmap.Types type : Heightmap.Types.values()) {
            if (type.isOpaque().test(target) != type.isOpaque().test(replacement)) return false;
        }
        return true;
    }
}
