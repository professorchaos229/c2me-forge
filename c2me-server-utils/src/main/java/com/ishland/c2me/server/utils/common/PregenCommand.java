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

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import com.mojang.datafixers.util.Either;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A pregenerator that asks for chunks in an order the chunk system can actually parallelise.
 *
 * <h2>Why a second pregenerator exists</h2>
 *
 * <p>Generation here plateaus at about ten of fifteen workers busy, and the scheduler
 * instrumentation says why: for 36% of a run there is nothing eligible to do, and 30% of all
 * attempts to lock a task's chunks are refused. Both come from the same cause. A chunk's step
 * needs its neighbours at the previous step, and the features step locks a 3x3 square of chunks
 * while it writes, so chunks close together cannot advance at the same time. When the eligible
 * work is a handful of chunks that happen to sit next to each other, workers idle while those few
 * tasks queue behind each other's locks -- which is exactly what the numbers show, refusals
 * peaking at 44-47% precisely when the queue is empty.
 *
 * <p>Existing pregenerators walk the region in reading or spiral order, so the chunks in flight at
 * any moment are neighbours by construction. Raising how many they keep in flight does not help --
 * measured at 50, 200 and 600 concurrent chunks, all within noise of each other -- because a
 * hundred adjacent chunks still share almost all of their dependencies.
 *
 * <p>That reasoning suggested spreading the requests out, and <b>it was wrong</b>. Measured on the
 * same region, wall time by how far apart the chunks in flight were held:
 *
 * <pre>
 *   reading order (no separation)   37 s
 *   16x16 tiles                     38 s
 *   32x32 tiles                     40 s
 *   lattice, 2 chunks apart         42 s
 *   lattice, 8 chunks apart         60 s
 *   lattice, 4 chunks apart         80 s
 * </pre>
 *
 * <p>Separation loses more than it gains. A chunk generated away from its neighbours pulls its own
 * pyramid of them up to intermediate statuses, and those unload again before the neighbours are
 * themselves requested, so the work is repeated. Lock contention is real -- 30% of attempts are
 * refused -- but reuse is worth more than avoiding it.
 *
 * <p>So this generates in reading order, which is what a sweeping front does naturally: each
 * chunk's northern neighbours were finished moments ago and are still resident. At that setting it
 * measures level with Chunky, which is the honest claim -- it is not faster, it is built in and
 * needs no second mod.
 */
public final class PregenCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME pregen");

    /**
     * Observers notified as each chunk reaches full status during a pregeneration.
     *
     * OPTIONAL AND ONE-WAY: C2ME depends on nothing here, and an empty list costs a reference
     * comparison per chunk. Register by reflection from the other side so neither mod needs the
     * other at build time.
     *
     * The contract that makes it useful: the chunk is FULL, its lighting is complete, and it is
     * still held by this pregeneration's forced ticket when the observer runs. Consumers that only
     * record the position and fetch it later will usually find it already unloaded.
     *
     * Observers run on the completing thread, not the server thread, and must not block - anything
     * expensive belongs on the consumer's own queue.
     */
    public static final java.util.List<Consumer<ChunkAccess>> CHUNK_PREGENERATED =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Edge of the square of chunks finished before moving on.
     *
     * <p>Thirty-two, which is a region file's width, and the single most valuable number in
     * this class. It was one, on the reasoning below that a reading-order sweep keeps a
     * chunk's northern neighbours resident -- true, and measured on a 4,225-chunk region where
     * the whole job touches about a hundred region files and locality cannot matter. It is
     * wrong at scale, and badly:
     *
     * <pre>
     *   17,015,625 chunks, tile  1:    66-80 chunks/s, IOWorker pinned at 99.9%
     *   17,015,625 chunks, tile 32:   ~390 chunks/s
     * </pre>
     *
     * <p>A 4125-by-4125 sweep in reading order crosses about 16,900 region files and returns to
     * each one on every row it spans, so every row re-opens, re-reads and re-flushes the same
     * files. Tiling to the region grid finishes a file's chunks while it is open. The neighbour
     * reuse the old default was protecting is still there inside a 32-chunk tile; what changed
     * is that the sweep no longer fights the storage layer for it.
     *
     * <p>The lesson is about the benchmark rather than the number: a region small enough to fit
     * in the page cache cannot show an I/O locality effect, and a default set from one is a
     * default set blind. An overnight run at the old value reached 7.4% of a job this value
     * would have taken most of the way through.
     */
    public static final int DEFAULT_TILE = 32;

    /**
     * Requests outstanding at once.
     *
     * <p>Five hundred and twelve. This was sixty-four, on a measurement that said depth
     * changed nothing, and that measurement was right about the build it was taken on and wrong
     * about this one. What changed is where the time goes: with the noise, surface and biome
     * work on the device and the mapping mod gone, the workers are no longer short of CPU, they
     * are short of tasks they are allowed to run. The features step locks the three-by-three
     * square it may write into, so at most one chunk in nine can be in its features step at a
     * time, and filling fifteen workers needs something like a hundred and thirty chunks of
     * front standing eligible at once. A queue of a hundred cannot supply that.
     *
     * <pre>
     *     64 outstanding   22.2 / 21.8 s   10.6 workers   17.0% refused
     *    512 outstanding   18.7 s
     *   2048 outstanding   19.0 / 18.4 s   11.4 workers   20.0% refused
     * </pre>
     *
     * <p>Sixteen percent, and the refusal rate goes up rather than down while the wall goes
     * down: a parked task costs nothing as long as the worker that could not take it has
     * something else to do. That is the whole lesson of this number. Refusals were read as the
     * problem for two rounds; they are a symptom, and the cure is more eligible work rather
     * than fewer conflicts. The win saturates by five hundred: two thousand is no faster and
     * keeps four times as many chunks resident.
     *
     * <p>The old numbers, kept because the reasoning that produced them is still right for the
     * build they were taken on -- 36.4 s at 64 against 35.1 s at 512, with occupancy at 12.6 of
     * 15 either way -- and because they show how easily depth and ordering are confounded:
     * against tile ordering, 512 looks like a 19% win only because that ordering starves the
     * queue. Vary one at a time.
     *
     * <p>And then it was cut to a hundred and twenty-eight, because everything above was
     * measured on a region that finishes in twenty seconds. Every chunk in flight is a chunk
     * resident, and on a run long enough to reach a steady state that is the difference
     * between a heap that collects and a heap that does not. On a 39-million-chunk job the
     * collector saturated at 512 and the rate fell to a fraction of what the same build does
     * on a short region; at 128 it did not. The live set stayed bounded either way -- holders
     * flat at 6,500 to 8,500, nothing accumulating -- so this is allocation pressure rather
     * than a leak, which is why it is invisible until the run outlasts the collector's slack.
     *
     * <p>Stated honestly: 512 was never re-measured at scale alongside the tile default above,
     * which is worth far more than this number and may well have paid for the extra residency.
     * 128 is the value a long run was actually measured at, so it is the one that ships.
     */
    public static final int DEFAULT_IN_FLIGHT = 128;

    private static volatile Task current;

    /** Where the off-thread chunk requests are issued from; they only queue work and return. */
    private static final java.util.concurrent.ExecutorService REQUESTERS =
            java.util.concurrent.Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "c2me-pregen-request");
                thread.setDaemon(true);
                return thread;
            });

    private PregenCommand() {
    }

    public static final class Task {
        private final ServerLevel level;
        private final long[] chunks;
        private final int inFlightLimit;
        private final int tile;
        private final Consumer<Component> feedback;
        private final GeneratedChunkIndex index;

        private final AtomicInteger submitted = new AtomicInteger();
        private final AtomicInteger completed = new AtomicInteger();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicLong failed = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
        private volatile boolean cancelled;
        private volatile long began;
        private volatile long ended;

        Task(ServerLevel level, long[] chunks, int tile, int inFlightLimit,
             Consumer<Component> feedback) {
            this.level = level;
            this.chunks = chunks;
            this.tile = tile;
            this.inFlightLimit = inFlightLimit;
            this.feedback = feedback;
            this.index = GeneratedChunkIndex.open(level);
        }

        public GeneratedChunkIndex index() {
            return this.index;
        }

        public int total() {
            return this.chunks.length;
        }

        public int done() {
            return this.completed.get();
        }

        public boolean finished() {
            return this.ended != 0;
        }

        public double elapsedSeconds() {
            long end = this.ended != 0 ? this.ended : System.nanoTime();
            return (end - this.began) / 1e9;
        }

        public String describe() {
            int done = this.completed.get();
            double seconds = elapsedSeconds();
            return String.format("%d/%d chunks (%.1f%%), %.0f chunks/s, %d in flight, %.0f s elapsed%s",
                    done, this.chunks.length, 100.0 * done / this.chunks.length,
                    seconds > 0 ? done / seconds : 0.0, this.inFlight.get(), seconds,
                    (this.skipped.get() > 0
                            ? String.format(", %d already generated", this.skipped.get()) : "")
                            + (this.failed.get() > 0
                            ? String.format(", %d failed", this.failed.get()) : ""));
        }

        void cancel() {
            this.cancelled = true;
        }

        /**
         * Keeps {@link #inFlightLimit} requests outstanding until the region is done.
         *
         * <p>Runs off the server thread deliberately. Asking for a chunk from the server thread
         * makes vanilla block that thread until the chunk is ready, which would serialise the
         * whole pregeneration behind the tick loop; from any other thread the request is queued
         * and a future comes back immediately.
         */
        void run() {
            this.began = System.nanoTime();
            long lastReport = this.began;
            // Saved on a timer rather than per mark: the file is rewritten whole, and a crash
            // between saves loses only marks, which costs redundant work and never a hole.
            long lastIndexSave = this.began;
            try {
                while (!this.cancelled) {
                    int next = this.submitted.get();
                    if (next >= this.chunks.length && this.inFlight.get() == 0) break;

                    while (!this.cancelled
                            && this.inFlight.get() < this.inFlightLimit
                            && this.submitted.get() < this.chunks.length) {
                        submitOne(this.submitted.getAndIncrement());
                    }

                    long now = System.nanoTime();
                    if (now - lastReport > 2_000_000_000L) {
                        lastReport = now;
                        LOGGER.info("{}", describe());
                    }
                    if (now - lastIndexSave > 30_000_000_000L) {
                        lastIndexSave = now;
                        this.index.save();
                    }
                    Thread.sleep(1L);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                LOGGER.error("Pregeneration failed", t);
            } finally {
                this.ended = System.nanoTime();
                //Unconditional: a cancelled run has as much worth recording as a finished one --
                //more, since a cancelled run is the one that will be restarted.
                this.index.save();
                String summary = String.format(
                        "Pregeneration %s: %d chunks in %.1f s (%.0f chunks/s), tile %d, %d in flight%s",
                        this.cancelled ? "cancelled" : "finished",
                        this.completed.get(), elapsedSeconds(),
                        elapsedSeconds() > 0 ? this.completed.get() / elapsedSeconds() : 0.0,
                        this.tile, this.inFlightLimit,
                        (this.skipped.get() > 0
                                ? String.format(", %d already generated and skipped",
                                        this.skipped.get()) : "")
                                + (this.failed.get() > 0
                                ? String.format(", %d failed", this.failed.get()) : ""));
                LOGGER.info("{}", summary);
                this.feedback.accept(Component.literal(summary).withStyle(ChatFormatting.GREEN));
                if (current == this) current = null;
            }
        }

        private void submitOne(int index) {
            long packed = this.chunks[index];
            int x = ChunkPos.getX(packed);
            int z = ChunkPos.getZ(packed);
            // Already finished on a previous run: nothing to ask for.
            //
            // This is the whole point of the index. The alternative is what this used to do --
            // request the chunk, let it load from the region file, observe that it is already
            // full, drop the ticket -- which runs at about 600 chunks/s and made restarting a
            // long sweep cost most of a day before it reached new ground. A bit test costs
            // nothing and, unlike a region-file probe, cannot race the chunk system.
            if (this.index.isGenerated(x, z)) {
                this.skipped.incrementAndGet();
                this.completed.incrementAndGet();
                return;
            }
            this.inFlight.incrementAndGet();
            final ChunkPos pos = new ChunkPos(x, z);
            final ServerChunkCache chunkSource = this.level.getChunkSource();
            final MinecraftServer server = this.level.getServer();
            CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> future;
            try {
                // A ticket of our own, added first and dropped when the chunk is done.
                //
                // Asking for the chunk without one looks like it works and does not: the ticket
                // getChunkFuture adds for itself expires within a tick, so every future resolves
                // almost at once to the right side of its Either -- UNLOADED -- and a whole
                // region "pregenerates" in a quarter of the time while generating nothing. The
                // forced ticket does not expire, so the chunk is held until it reaches full.
                future = CompletableFuture
                        .runAsync(() -> chunkSource.addRegionTicket(TicketType.FORCED, pos, 0, pos),
                                server)
                        // Back off the server thread before asking: on it, getChunkFuture blocks
                        // the tick loop until the chunk is ready.
                        .thenComposeAsync(
                                ignored -> chunkSource.getChunkFuture(x, z, ChunkStatus.FULL, true),
                                REQUESTERS);
            } catch (Throwable t) {
                this.inFlight.decrementAndGet();
                this.completed.incrementAndGet();
                if (this.failed.getAndIncrement() == 0) {
                    LOGGER.warn("Could not request chunk {} {}", x, z, t);
                }
                return;
            }
            future.whenComplete((either, throwable) -> {
                // A chunk that could not be loaded comes back as a *successful* future holding
                // the right side of an Either. Counting those as done would report a
                // pregeneration finishing in a fraction of the time while leaving the region
                // ungenerated, so the result is inspected rather than merely awaited.
                boolean ok = throwable == null && either != null && either.left().isPresent();
                // The one place a bit may be set: the future resolved to a chunk, so this chunk
                // is full. Anything weaker -- that the chunk exists, that a region file has an
                // entry for it -- would also match the proto chunks worldgen leaves around the
                // fringe of generated ground, and skipping those would pit the world with holes
                // no later run would repair.
                if (ok) {
                    this.index.mark(x, z);
                }
                if (!ok && this.failed.getAndIncrement() == 0) {
                    LOGGER.warn("Chunk {} {} did not reach full status: {}", x, z,
                            throwable != null ? throwable
                                    : (either == null ? "no result" : either.right().orElse(null)));
                }
                //Hand the finished chunk to anything watching, BEFORE the ticket is dropped.
                //
                //This is the only moment the chunk is both complete and guaranteed still resident:
                //the forced ticket is released on the next server tick, after which a pregen running
                //at hundreds of chunks a second unloads it almost immediately. An observer that
                //merely records the position and looks it up later loses the race.
                //
                //It exists because a chunk reaching FULL this way does not look like a normal load
                //to the rest of the ecosystem, so mods that build derived data per chunk see
                //nothing. Voxy is the case that prompted it: eleven hours of pregeneration at
                //71 chunks/s produced 2.8M chunks of terrain and a 3.4 MB LOD database, because its
                //ingest never fired and the work had to be redone by a separate offline pass.
                if (ok && !CHUNK_PREGENERATED.isEmpty()) {
                    ChunkAccess chunk = either.left().orElse(null);
                    if (chunk != null) {
                        for (var observer : CHUNK_PREGENERATED) {
                            try {
                                observer.accept(chunk);
                            } catch (Throwable t) {
                                //An observer must never be able to fail a pregeneration.
                                if (this.failed.get() == 0) {
                                    LOGGER.warn("Pregen chunk observer failed for {} {}", x, z, t);
                                }
                            }
                        }
                    }
                }
                this.completed.incrementAndGet();
                this.inFlight.decrementAndGet();
                server.execute(() -> chunkSource.removeRegionTicket(TicketType.FORCED, pos, 0, pos));
            });
        }
    }

    /**
     * Tile order: finish one square of {@code tile} x {@code tile} chunks before starting the
     * next, and walk each tile in reading order.
     *
     * <p>The point is the shape of the set of chunks in flight at any instant. Reading order
     * across the whole region makes it a long thin strip, so most of a chunk's neighbours are
     * either long finished or not started; a tile keeps it square, so the dependencies a chunk
     * needs are the chunks around it that are resident right now.
     *
     * <p>The obvious alternative -- spreading requests out so their 3x3 feature locks cannot
     * overlap -- was tried and is much worse. Lattices at 8, 4 and 2 chunks of separation
     * measured 60, 80 and 42 seconds against 31 for plain reading order on the same region. A
     * separated chunk pulls its own pyramid of neighbours to intermediate statuses, and those
     * unload before the neighbours themselves are requested, so the work is done again. Lock
     * contention is real -- 30% of attempts are refused -- but it is cheaper than losing reuse.
     *
     * <p>THE TILES THEMSELVES GO NEAREST-CENTRE FIRST, and that matters more than it sounds.
     * Reading order across tiles starts at the {@code (minX, minZ)} corner, so a run that does not
     * finish leaves a band along one edge of the target square and nothing anywhere else. On a
     * radius of 34000 blocks -- 18 million chunks -- an interrupted run left a strip 30000 blocks
     * from spawn and no new terrain a player could reach; the LOD built from it rendered as
     * floating ribbons at the horizon, which looks like a rendering fault and is not one. Ordering
     * the tiles by distance from the centre makes every prefix of the work a usable disc around
     * the middle, so an interrupted pregeneration is short rather than useless, and a radius chosen
     * too large degrades into "as far out as it got" instead of "the wrong place entirely".
     *
     * <p>Locality is unaffected: the ordering applies to whole tiles, and each tile is still walked
     * in reading order, so the set of chunks in flight is the same square it was.
     */
    static long[] order(int minX, int minZ, int maxX, int maxZ, int tile) {
        int width = maxX - minX + 1;
        int height = maxZ - minZ + 1;
        long[] out = new long[width * height];
        int at = 0;
        for (long packedTile : tilesNearestCentreFirst(minX, minZ, maxX, maxZ, tile)) {
            int tileZ = (int) (packedTile >> 32);
            int tileX = (int) packedTile;
            {
                int lastZ = Math.min(tileZ + tile - 1, maxZ);
                int lastX = Math.min(tileX + tile - 1, maxX);
                for (int z = tileZ; z <= lastZ; z++) {
                    for (int x = tileX; x <= lastX; x++) {
                        out[at++] = ChunkPos.asLong(x, z);
                    }
                }
            }
        }
        if (at != out.length) {
            throw new IllegalStateException("ordered " + at + " of " + out.length + " chunks");
        }
        return out;
    }

    /**
     * Tile origins, nearest to the centre of the target square first.
     *
     * <p>Distance is measured from tile CENTRE to target centre, not from tile origin: origins are
     * all at the same corner of their tile, so using them biases the order by half a tile toward
     * -X/-Z and puts the centre tile itself a few places late. Ties break on Z then X only so the
     * order is deterministic -- two runs of the same pregeneration enumerate identically, which is
     * what makes a resumed run comparable to the one it continues.
     */
    private static long[] tilesNearestCentreFirst(int minX, int minZ, int maxX, int maxZ, int tile) {
        double centreX = (minX + maxX) / 2.0;
        double centreZ = (minZ + maxZ) / 2.0;
        java.util.List<long[]> tiles = new java.util.ArrayList<>();
        for (int tileZ = minZ; tileZ <= maxZ; tileZ += tile) {
            for (int tileX = minX; tileX <= maxX; tileX += tile) {
                double midX = tileX + (Math.min(tileX + tile - 1, maxX) - tileX) / 2.0;
                double midZ = tileZ + (Math.min(tileZ + tile - 1, maxZ) - tileZ) / 2.0;
                double dx = midX - centreX;
                double dz = midZ - centreZ;
                //Scaled to an integer key so the sort cannot depend on floating-point tie-breaking.
                long distance = Math.round((dx * dx + dz * dz) * 4.0);
                tiles.add(new long[]{distance, tileZ, tileX});
            }
        }
        tiles.sort((a, b) -> {
            int c = Long.compare(a[0], b[0]);
            if (c != 0) return c;
            c = Long.compare(a[1], b[1]);
            return c != 0 ? c : Long.compare(a[2], b[2]);
        });
        long[] out = new long[tiles.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (tiles.get(i)[1] << 32) | (tiles.get(i)[2] & 0xFFFFFFFFL);
        }
        return out;
    }

    public static synchronized boolean start(ServerLevel level, int centerBlockX, int centerBlockZ,
                                             int radiusBlocks, int tile, int inFlight,
                                             Consumer<Component> feedback) {
        // Not an assertion about a caller's manners: a null level here starts a background thread
        // that dies on its first chunk, after the command has already reported success. Refusing
        // at the door keeps the failure where someone can read it. Callers that can produce a
        // null -- a command typed before the worlds are loaded -- check first and say so.
        java.util.Objects.requireNonNull(level, "pregeneration needs a level; none was loaded");
        if (current != null && !current.finished()) return false;
        int centerX = centerBlockX >> 4;
        int centerZ = centerBlockZ >> 4;
        int radius = Math.max(0, radiusBlocks >> 4);
        long[] chunks = order(centerX - radius, centerZ - radius, centerX + radius,
                centerZ + radius, Math.max(1, tile));
        Task task = new Task(level, chunks, tile, Math.max(1, inFlight), feedback);
        current = task;
        Thread thread = new Thread(task::run, "c2me-pregen");
        thread.setDaemon(true);
        thread.start();
        LOGGER.info("Pregenerating {} chunks around ({}, {}) in {}, tile {}, {} in flight",
                chunks.length, centerBlockX, centerBlockZ, level.dimension().location(),
                tile, inFlight);
        return true;
    }

    /**
     * The index for a level, reusing the running pregeneration's own instance where there is one.
     *
     * <p>Two instances over one file would each hold their own copy of the bitmap and each write it
     * out whole, so whichever saved last would silently discard the other's marks.
     */
    public static GeneratedChunkIndex indexFor(ServerLevel level) {
        final Task task = current;
        if (task != null && task.level == level) {
            return task.index;
        }
        return GeneratedChunkIndex.open(level);
    }

    public static Task current() {
        Task task = current;
        return task != null && !task.finished() ? task : null;
    }

    public static boolean stop() {
        Task task = current();
        if (task == null) return false;
        task.cancel();
        return true;
    }
}
