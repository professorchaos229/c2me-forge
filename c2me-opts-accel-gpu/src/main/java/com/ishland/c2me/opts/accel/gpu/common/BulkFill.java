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

package com.ishland.c2me.opts.accel.gpu.common;

import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Writes a GPU fill result into a chunk's sections all at once.
 *
 * <p>Vanilla's fill loop places the 180,224 blocks of a chunk one {@code setBlockState} at a
 * time: a palette lookup, a bit-storage write, the threading detector's semaphore, three
 * counters, two heightmap updates and a fluid-state check per block, plus a palette resize and
 * a 4,096-entry copy the first time each section sees a non-air block. With every block already
 * decided on the device, all of it is bookkeeping around data that exists in one array. This
 * packs each section's palette and 4-bit storage directly, hands them to the container through
 * the same read path the network uses, and computes the two heightmaps by scanning the columns
 * of the array.
 *
 * <p>The result is what the loop would have produced: the same block in every position, the
 * same heightmap values, the same fluid-update positions in the same order, and the section
 * counts recomputed by vanilla's own {@code recalcBlockCounts}. The two things the loop does
 * that are not reproduced are its palette id order -- unobservable, since blocks are looked up
 * by value and serialisation rebuilds the palette from storage order -- and the interpolation
 * state it leaves behind, which nothing after the noise step reads.
 *
 * <p>Everything that could refuse is checked before the first write, so a chunk either takes
 * this path completely or vanilla's loop runs on untouched sections.
 */
public final class BulkFill {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Compare every block and heightmap value against the fill after writing. */
    public static final boolean VERIFY = Boolean.getBoolean("c2me.gpu.verifyBulk");

    /** What the container picks for two to sixteen palette entries. */
    private static final int LINEAR_BITS = 4;
    private static final int SECTION_LONGS = 4096 / (64 / LINEAR_BITS);

    private static final AtomicLong written = new AtomicLong();
    private static final AtomicLong declined = new AtomicLong();
    private static final AtomicLong verified = new AtomicLong();
    private static final AtomicLong mismatches = new AtomicLong();

    private BulkFill() {
    }

    /**
     * Writes the fill into the chunk, or writes nothing.
     *
     * @param minCellY the first cell row vanilla's loop would fill, in cells
     * @param cellCountY how many cell rows it would fill
     * @param cellHeight blocks per cell row
     * @param cellWidth blocks per cell column; the fluid-update order follows it
     * @return false if the chunk did not qualify, in which case nothing was touched
     */
    public static boolean write(ChunkAccess chunk, GpuFill.Result fill, BlockState defaultBlock,
                                int minCellY, int cellCountY, int cellHeight, int cellWidth) {
        final byte[] codes = fill.codes();
        final BlockState[] palette = fill.palette();
        final int fillMinY = fill.minY();
        final int fillHeight = fill.height();
        final int minX = chunk.getPos().getMinBlockX();
        final int minZ = chunk.getPos().getMinBlockZ();
        // The loop's own range; the fill must cover exactly it, or the two would place
        // different rows.
        final int loopMinY = minCellY * cellHeight;
        final int loopHeight = cellCountY * cellHeight;
        if (fill.minX() != minX || fill.minZ() != minZ
                || loopMinY != fillMinY || loopHeight != fillHeight
                || fillHeight <= 0 || codes.length != 256 * fillHeight) {
            return decline("fill range differs from the loop's");
        }
        if (fillMinY < chunk.getMinBuildHeight()
                || fillMinY + fillHeight > chunk.getMaxBuildHeight()) {
            return decline("fill range outside the chunk");
        }
        if (cellWidth <= 0 || 16 % cellWidth != 0) {
            return decline("cell width does not divide a chunk");
        }

        // Per-code tables. A code with no state cannot be written, and vanilla's loop skips
        // exactly the air state -- CAVE_AIR, were a rule to produce it, is placed.
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState[] states = new BlockState[16];
        final boolean[] skip = new boolean[16];
        final boolean[] surfaceOpaque = new boolean[16];
        final boolean[] oceanOpaque = new boolean[16];
        final boolean[] fluid = new boolean[16];
        for (int code = 0; code < 16; code++) {
            BlockState state = palette[code];
            if (state == null && code == 0) state = defaultBlock;
            states[code] = state;
            if (state == null) continue;
            skip[code] = state == air;
            surfaceOpaque[code] = !state.isAir();
            oceanOpaque[code] = state.blocksMotion();
            fluid[code] = !state.getFluidState().isEmpty();
        }
        int used = 0;
        for (byte code : codes) used |= 1 << (code & 15);
        for (int code = 0; code < 16; code++) {
            if ((used & (1 << code)) != 0 && states[code] == null) {
                return decline("the fill uses a code with no block state");
            }
        }

        final int minSection = chunk.getMinSection();
        final int firstSection = (fillMinY >> 4) - minSection;
        final int lastSection = ((fillMinY + fillHeight - 1) >> 4) - minSection;
        for (int s = firstSection; s <= lastSection; s++) {
            // The loop overwrites terrain into whatever is there and leaves the rest; that
            // cannot be expressed as a whole-section write, so a section that already holds
            // blocks sends the chunk to the loop.
            if (!chunk.getSection(s).hasOnlyAir()) {
                return decline("a section already holds blocks");
            }
        }

        // ---- sections
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(64 + SECTION_LONGS * 8));
        final long[] packed = new long[SECTION_LONGS];
        final int[] ids = new int[16];
        final List<BlockState> sectionPalette = new ArrayList<>(16);
        for (int s = firstSection; s <= lastSection; s++) {
            final int sectionMinY = (s + minSection) << 4;
            Arrays.fill(ids, -1);
            sectionPalette.clear();
            // Id 0 is air, as it is in a container that has only ever been resized from its
            // initial single air value.
            sectionPalette.add(air);
            boolean any = false;
            for (int y = 0; y < 16; y++) {
                final int iy = sectionMinY + y - fillMinY;
                if (iy < 0 || iy >= fillHeight) continue;
                for (int z = 0; z < 16; z++) {
                    int column = z * fillHeight + iy;
                    for (int x = 0; x < 16; x++, column += 16 * fillHeight) {
                        final int code = codes[column] & 15;
                        if (skip[code]) continue;
                        int id = ids[code];
                        if (id < 0) {
                            id = sectionPalette.size();
                            ids[code] = id;
                            sectionPalette.add(states[code]);
                        }
                        final int index = (y << 8) | (z << 4) | x;
                        packed[index >> 4] |= (long) id << ((index & 15) << 2);
                        any = true;
                    }
                }
            }
            if (!any) continue;
            if (sectionPalette.size() > (1 << LINEAR_BITS)) {
                // Sixteen codes cannot exceed this; it is checked because the alternative is
                // silent corruption of the palette array.
                throw new IllegalStateException(sectionPalette.size() + " palette entries in one section");
            }
            buf.clear();
            buf.writeByte(LINEAR_BITS);
            buf.writeVarInt(sectionPalette.size());
            for (BlockState state : sectionPalette) {
                buf.writeVarInt(Block.BLOCK_STATE_REGISTRY.getId(state));
            }
            buf.writeVarInt(SECTION_LONGS);
            for (long word : packed) buf.writeLong(word);
            final LevelChunkSection section = chunk.getSection(s);
            // fillFromNoise holds every section's threading-detector lock for the whole fill --
            // which is why vanilla's loop writes with useLocks=false -- and read() takes the
            // same lock, which is a plain semaphore and not reentrant. Hand it back around the
            // read; nothing else touches this chunk's sections while the noise step runs.
            section.release();
            try {
                section.getStates().read(buf);
            } finally {
                section.acquire();
            }
            section.recalcBlockCounts();
            Arrays.fill(packed, 0L);
        }

        // ---- heightmaps: the highest opaque block of each column, as the loop's top-down
        // updates leave them. Motion-blocking implies not-air, so one scan finds both.
        final Heightmap ocean = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        final Heightmap surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                final int column = (x * 16 + z) * fillHeight;
                boolean surfaceFound = false;
                for (int iy = fillHeight - 1; iy >= 0; iy--) {
                    final int code = codes[column + iy] & 15;
                    if (!surfaceFound && surfaceOpaque[code]) {
                        surfaceFound = true;
                        surface.update(x, fillMinY + iy, z, states[code]);
                    }
                    if (oceanOpaque[code]) {
                        ocean.update(x, fillMinY + iy, z, states[code]);
                        break;
                    }
                }
            }
        }

        // ---- fluid updates, in the loop's order: cell column by cell column, each top-down.
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        final int cellsXZ = 16 / cellWidth;
        for (int cx = 0; cx < cellsXZ; cx++) {
            for (int cz = 0; cz < cellsXZ; cz++) {
                for (int iy = fillHeight - 1; iy >= 0; iy--) {
                    for (int ix = 0; ix < cellWidth; ix++) {
                        final int x = cx * cellWidth + ix;
                        for (int iz = 0; iz < cellWidth; iz++) {
                            final int z = cz * cellWidth + iz;
                            final int code = codes[(x * 16 + z) * fillHeight + iy] & 0xFF;
                            if ((code & GpuFill.UPDATE_BIT) != 0 && fluid[code & 15]) {
                                chunk.markPosForPostprocessing(pos.set(minX + x, fillMinY + iy, minZ + z));
                            }
                        }
                    }
                }
            }
        }

        written.incrementAndGet();
        if (VERIFY) verify(chunk, fill, states, skip, surfaceOpaque, oceanOpaque);
        return true;
    }

    private static boolean decline(String reason) {
        if (declined.getAndIncrement() == 0) {
            LOGGER.info("Bulk write declined for a chunk ({}); vanilla's loop places its blocks", reason);
        }
        return false;
    }

    /** Reads every block and heightmap value back and compares it with the fill. */
    private static void verify(ChunkAccess chunk, GpuFill.Result fill, BlockState[] states,
                               boolean[] skip, boolean[] surfaceOpaque, boolean[] oceanOpaque) {
        final byte[] codes = fill.codes();
        final int fillMinY = fill.minY();
        final int fillHeight = fill.height();
        final int minX = chunk.getPos().getMinBlockX();
        final int minZ = chunk.getPos().getMinBlockZ();
        // getHeight answers the highest opaque block's y, one below the raw heightmap value;
        // an empty column answers one below the floor.
        final int none = chunk.getMinBuildHeight() - 1;
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        long bad = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int expectSurface = none;
                int expectOcean = none;
                for (int iy = fillHeight - 1; iy >= 0; iy--) {
                    final int code = codes[(x * 16 + z) * fillHeight + iy] & 15;
                    final int y = fillMinY + iy;
                    final BlockState expected = skip[code] ? air : states[code];
                    final BlockState actual = chunk.getBlockState(pos.set(minX + x, y, minZ + z));
                    if (actual != expected && bad++ < 8) {
                        LOGGER.error("Bulk write mismatch at ({}, {}, {}): wrote {} expected {}",
                                minX + x, y, minZ + z, actual, expected);
                    }
                    if (surfaceOpaque[code] && expectSurface == none) expectSurface = y;
                    if (oceanOpaque[code] && expectOcean == none) expectOcean = y;
                }
                final int surface = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z);
                final int ocean = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
                if ((surface != expectSurface || ocean != expectOcean) && bad++ < 8) {
                    LOGGER.error("Bulk write heightmap mismatch at ({}, {}): surface {} expected {}, ocean {} expected {}",
                            minX + x, minZ + z, surface, expectSurface, ocean, expectOcean);
                }
            }
        }
        verified.incrementAndGet();
        mismatches.addAndGet(bad);
    }

    public static String describe() {
        long n = written.get();
        long d = declined.get();
        if (n + d == 0) return "";
        StringBuilder sb = new StringBuilder(String.format("; bulk write: %d chunks, %d declined", n, d));
        if (VERIFY) {
            sb.append(String.format("; bulk verification: %d chunks compared, %d mismatches",
                    verified.get(), mismatches.get()));
        }
        return sb.toString();
    }
}
