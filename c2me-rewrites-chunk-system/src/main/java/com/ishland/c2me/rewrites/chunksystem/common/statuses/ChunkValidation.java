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

package com.ishland.c2me.rewrites.chunksystem.common.statuses;

import com.ishland.c2me.rewrites.chunksystem.mixin.access.ILevelChunkSectionAccess;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Checks a generated chunk's derived data against its blocks, once the blocks are final.
 *
 * <p>A block write keeps three things in step with the storage: the section's block counters,
 * the chunk's heightmaps, and (not checked here) the light. A race between two writers would
 * corrupt exactly those without any exception, and a section whose counter says it is empty
 * is dropped on save. So with {@code -Dc2me.debug.validateChunks=true} every chunk is checked
 * after its initialize-light step, when no neighbour's features can still write into it:
 * every section's counters are recounted, and every column's four heightmaps are recomputed
 * from the blocks the way {@code Heightmap.primeHeightmaps} would, and compared.
 */
public final class ChunkValidation {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME ChunkValidation");

    public static final boolean ENABLED = Boolean.getBoolean("c2me.debug.validateChunks");

    private static final Heightmap.Types[] TYPES = {
            Heightmap.Types.WORLD_SURFACE, Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Heightmap.Types.OCEAN_FLOOR,
    };

    private static final AtomicLong chunks = new AtomicLong();
    private static final AtomicLong sectionsChecked = new AtomicLong();
    private static final AtomicLong sectionMismatches = new AtomicLong();
    private static final AtomicLong columnsChecked = new AtomicLong();
    private static final AtomicLong heightMismatches = new AtomicLong();
    private static final AtomicLong reported = new AtomicLong();

    private ChunkValidation() {
    }

    public static void validate(ChunkAccess chunk) {
        int minY = chunk.getMinBuildHeight();
        int height = chunk.getHeight();
        LevelChunkSection[] sections = chunk.getSections();
        long badSections = 0;
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            int nonEmpty = 0;
            int ticking = 0;
            int fluids = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        if (!state.isAir()) {
                            nonEmpty++;
                            if (state.isRandomlyTicking()) ticking++;
                        }
                        if (!state.getFluidState().isEmpty()) fluids++;
                    }
                }
            }
            ILevelChunkSectionAccess access = (ILevelChunkSectionAccess) section;
            // Vanilla's recount adds fluid blocks to the non-empty count a second time and its
            // incremental update does not, so the stored count is anywhere between the two; the
            // property a lost update would break is whether the section counts as empty.
            int stored = access.c2me$nonEmptyBlockCount();
            boolean emptyWrong = (stored == 0) != (nonEmpty == 0);
            boolean outOfRange = stored < nonEmpty || stored > nonEmpty + fluids;
            if (emptyWrong || outOfRange) {
                badSections++;
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("section counters differ at chunk {} section {}: non-empty {} stored, {} blocks and {} fluids counted, ticking {} vs {}",
                            chunk.getPos(), i, stored, nonEmpty, fluids, access.c2me$tickingBlockCount(), ticking);
                }
            }
        }
        sectionsChecked.addAndGet(sections.length);
        sectionMismatches.addAndGet(badSections);

        long badColumns = 0;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (Heightmap.Types type : TYPES) {
                    Predicate<BlockState> opaque = type.isOpaque();
                    int expected = minY - 1;
                    for (int y = minY + height - 1; y >= minY; y--) {
                        int index = (y - minY) >> 4;
                        LevelChunkSection section = sections[index];
                        if (section.hasOnlyAir()) {
                            y = (index << 4) + minY;
                            continue;
                        }
                        if (opaque.test(section.getBlockState(x, y & 15, z))) {
                            expected = y;
                            break;
                        }
                    }
                    int actual = chunk.getHeight(type, x, z);
                    if (actual != expected) {
                        badColumns++;
                        if (reported.getAndIncrement() < 16) {
                            LOGGER.warn("heightmap {} differs at chunk {} column {} {}: stored {} recomputed {}",
                                    type, chunk.getPos(), x, z, actual, expected);
                        }
                        break;
                    }
                }
            }
        }
        columnsChecked.addAndGet(256);
        heightMismatches.addAndGet(badColumns);

        long n = chunks.incrementAndGet();
        if (n % 500 == 0) LOGGER.info("{}", describe());
    }

    public static String describe() {
        return String.format("validated %d chunks: %d of %d sections with wrong counters, %d of %d columns with a wrong heightmap",
                chunks.get(), sectionMismatches.get(), sectionsChecked.get(), heightMismatches.get(), columnsChecked.get());
    }
}
