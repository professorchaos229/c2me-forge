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

package com.ishland.c2me.server.utils.common;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A record of which chunks have been generated to {@code full}, so a pregeneration can skip them
 * instead of asking the chunk system about them one at a time.
 *
 * <h2>Why this exists</h2>
 *
 * <p>Re-running a pregeneration over ground that is already generated is not free. Every chunk
 * still goes through the whole request path -- a forced ticket, a future, a load from the region
 * file, a status check, then a ticket removal on the server thread -- and that path measures at
 * about 600 chunks/s. Restarting a 39-million-chunk sweep therefore costs about eighteen hours
 * before it reaches new ground, which makes a long pregeneration effectively unrestartable.
 *
 * <p>A bit per chunk answers the same question from memory. The skip path here does no I/O, takes
 * no lock and touches nothing the chunk system owns.
 *
 * <h2>What a set bit means</h2>
 *
 * <p><strong>A set bit means the chunk reached {@code full} status.</strong> It does not mean the
 * chunk exists on disk, and the difference is the whole reason this class is written the way it
 * is. Worldgen writes neighbours out at proto statuses -- a chunk needs its neighbours at the
 * previous step, so generating a region leaves a fringe of chunks in the region file that are
 * present but not finished. A region file entry therefore proves only that something was written
 * there. Treating that as "generated" would skip those fringe chunks permanently and leave the
 * world pitted with holes that no later pregeneration would ever repair.
 *
 * <p>So the only thing that ever sets a bit is {@link PregenCommand}'s completion handler, at the
 * one moment the chunk is provably complete: the future resolved to the left side of its Either.
 * There is deliberately no "scan the region files and mark what is there" path.
 *
 * <h2>Failure is one-directional</h2>
 *
 * <p>Every failure mode is arranged to lose marks rather than invent them. A lost mark costs one
 * chunk of redundant work; a wrong mark costs a hole in the world that nothing will fix. So an
 * unreadable, truncated or unknown-version file is discarded and started over rather than
 * salvaged, a crash between saves simply loses the interval, and the races in {@link #mark} can
 * drop a concurrent update but can never fabricate one.
 *
 * <h2>Layout</h2>
 *
 * <p>One bit per chunk, grouped by region: 32x32 chunks is 1024 bits, so a region is 16 longs and
 * the file is 136 bytes per region that has any generated chunk in it. A 39-million-chunk sweep
 * spans about 38000 regions, which is roughly 5 MB -- small enough to hold in memory in full and
 * to rewrite whole on every save, which is what makes the atomic-replace save trivially correct.
 *
 * <p>The file lives in the dimension's own directory, so deleting the world deletes the index with
 * it. An index that outlived its world would claim chunks of a world that no longer exists.
 */
public final class GeneratedChunkIndex {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME pregen index");

    /** "C2MG" -- so a wrong file is rejected rather than parsed into nonsense. */
    private static final int MAGIC = 0x43324D47;
    private static final int VERSION = 1;

    /** 32x32 chunks per region, one bit each, 64 bits per long. */
    private static final int LONGS_PER_REGION = (32 * 32) / Long.SIZE;

    private static final String FILE_NAME = "c2me_generated_chunks.bin";

    private final Path file;
    private final Map<Long, long[]> regions = new ConcurrentHashMap<>();
    private final AtomicLong marked = new AtomicLong();
    private volatile boolean dirty;

    //Package-private rather than private so the tests can build one against a temp file: the
    //bit arithmetic and the file round-trip are the parts worth testing, and neither needs a level.
    GeneratedChunkIndex(Path file) {
        this.file = file;
    }

    /**
     * Opens the index for a level, reading whatever is already on disk.
     *
     * <p>The path is the dimension directory rather than the world root: chunk coordinates mean
     * different things in different dimensions, so the overworld's index must not be consulted for
     * the nether. Overworld resolves to the world root itself, which is what vanilla does with its
     * own per-dimension data.
     */
    public static GeneratedChunkIndex open(ServerLevel level) {
        final MinecraftServer server = level.getServer();
        //Normalised only so the path reads cleanly where it is printed: LevelResource.ROOT is "."
        //and the overworld adds another, so the raw form comes out as ".\world\.\<file>".
        final Path dimensionDir = DimensionType.getStorageFolder(
                level.dimension(), server.getWorldPath(LevelResource.ROOT));
        final GeneratedChunkIndex index =
                new GeneratedChunkIndex(dimensionDir.resolve(FILE_NAME).normalize());
        index.load();
        return index;
    }

    /** Region key, packed the way chunk positions are: high word x, low word z. */
    private static long regionKey(int chunkX, int chunkZ) {
        return (((long) (chunkX >> 5)) << 32) | ((chunkZ >> 5) & 0xFFFFFFFFL);
    }

    /** Bit index of a chunk within its region, 0..1023. */
    private static int bitIndex(int chunkX, int chunkZ) {
        return ((chunkZ & 31) << 5) | (chunkX & 31);
    }

    /**
     * Whether this chunk is known to have reached full status.
     *
     * <p>Reads no lock and may see a mark that another thread has just made, or miss it. Missing
     * one costs a chunk of redundant work, which is the direction this class errs in everywhere.
     */
    public boolean isGenerated(int chunkX, int chunkZ) {
        final long[] bits = this.regions.get(regionKey(chunkX, chunkZ));
        if (bits == null) {
            return false;
        }
        final int bit = bitIndex(chunkX, chunkZ);
        return (bits[bit >> 6] & (1L << (bit & 63))) != 0;
    }

    /**
     * Records that a chunk reached full status.
     *
     * <p>Call this only where that is proven. Two threads marking the same region can lose one of
     * the two updates; that is accepted for the same reason the unlocked read is, and is why this
     * does not bother with atomics.
     */
    public void mark(int chunkX, int chunkZ) {
        final long[] bits = this.regions.computeIfAbsent(
                regionKey(chunkX, chunkZ), key -> new long[LONGS_PER_REGION]);
        final int bit = bitIndex(chunkX, chunkZ);
        final int word = bit >> 6;
        final long mask = 1L << (bit & 63);
        synchronized (bits) {
            if ((bits[word] & mask) != 0) {
                return;
            }
            bits[word] |= mask;
        }
        this.marked.incrementAndGet();
        this.dirty = true;
    }

    /** How many chunks are marked, and across how many regions. */
    public long markedChunks() {
        return this.marked.get();
    }

    public int regionCount() {
        return this.regions.size();
    }

    public Path path() {
        return this.file;
    }

    public boolean isDirty() {
        return this.dirty;
    }

    //Package-private for the same reason as the constructor: the round-trip is worth testing.
    void load() {
        if (!Files.isRegularFile(this.file)) {
            return;
        }
        long count = 0;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(this.file), 1 << 16))) {
            if (in.readInt() != MAGIC) {
                LOGGER.warn("{} is not a chunk index; ignoring it", this.file);
                return;
            }
            final int version = in.readInt();
            if (version != VERSION) {
                //Nothing here is worth a migration: the index rebuilds itself as chunks are
                //generated, and a wrong guess about an old layout would mark chunks that were
                //never finished.
                LOGGER.warn("{} is version {}, expected {}; starting a fresh index",
                        this.file, version, VERSION);
                return;
            }
            final int regionCount = in.readInt();
            for (int i = 0; i < regionCount; i++) {
                final long key = in.readLong();
                final long[] bits = new long[LONGS_PER_REGION];
                for (int w = 0; w < LONGS_PER_REGION; w++) {
                    bits[w] = in.readLong();
                    count += Long.bitCount(bits[w]);
                }
                this.regions.put(key, bits);
            }
        } catch (IOException | RuntimeException e) {
            //A half-written index is not repaired, it is dropped. See "failure is one-directional".
            LOGGER.warn("Could not read {}; starting a fresh index", this.file, e);
            this.regions.clear();
            this.marked.set(0);
            return;
        }
        this.marked.set(count);
        LOGGER.info("Loaded {} generated chunks across {} regions from {}",
                count, this.regions.size(), this.file);
    }

    /**
     * Writes the index out, replacing the previous one atomically.
     *
     * <p>Whole-file rather than incremental: at a few megabytes the simplicity is worth more than
     * the writes, and a temp-file-then-move means a crash mid-save leaves the previous index
     * intact rather than a truncated one.
     */
    public synchronized void save() {
        if (!this.dirty) {
            return;
        }
        //Cleared first: a mark arriving during the write is either included below or leaves the
        //flag set for the next save. Clearing afterwards could swallow it.
        this.dirty = false;
        final Path tmp = this.file.resolveSibling(FILE_NAME + ".tmp");
        try {
            Files.createDirectories(this.file.getParent());
            //Snapshot before writing anything. Marking runs concurrently with this, and asking the
            //map for its size and then iterating it are two different questions: a region added in
            //between would make the count in the header disagree with the number of records that
            //follow, and a header that lies about its own length is how a file stops being
            //readable at all. The array costs a few hundred KB for one save.
            @SuppressWarnings("unchecked")
            final Map.Entry<Long, long[]>[] snapshot = this.regions.entrySet().toArray(new Map.Entry[0]);
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16))) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeInt(snapshot.length);
                for (Map.Entry<Long, long[]> entry : snapshot) {
                    out.writeLong(entry.getKey());
                    final long[] bits = entry.getValue();
                    synchronized (bits) {
                        for (int w = 0; w < LONGS_PER_REGION; w++) {
                            out.writeLong(bits[w]);
                        }
                    }
                }
            }
            try {
                Files.move(tmp, this.file,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, this.file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            this.dirty = true;
            LOGGER.warn("Could not write {}", this.file, e);
        }
    }

    /** Drops every mark, on disk and in memory. */
    public synchronized void clear() {
        this.regions.clear();
        this.marked.set(0);
        this.dirty = true;
        save();
    }
}
