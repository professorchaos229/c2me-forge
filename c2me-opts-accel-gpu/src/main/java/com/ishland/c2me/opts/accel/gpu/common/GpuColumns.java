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

import com.ishland.c2me.base.common.AquiferCellCache;
import com.ishland.c2me.opts.accel.gpu.mixin.access.IXoroshiroFactoryAccess;
import com.ishland.c2me.opts.accel.gpu.runtime.CLFillProgram;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Decides chunks on the device ahead of the steps that need them.
 *
 * <p>Two steps want the same thing. Structure placement's {@code iterateNoiseColumn} walks a
 * column through the full block-state rule to find the ground; it asks about a chunk's own
 * columns, several times over, before the chunk has any terrain. The noise step, some
 * milliseconds later, decides every block of the same chunk. So when the chunk system says a
 * chunk's structure step is scheduled, the device decides the whole chunk right then, on a
 * prefetch thread, with no structure beard -- vanilla's column walk has none either -- and the
 * result is kept: its two height maps answer the structure queries, its cells seed the CPU
 * aquifer cache for the carvers, and its blocks are handed to the noise step, which for a
 * chunk without structure pieces then has nothing left to compute.
 *
 * <p>Anything the device cannot take -- no program yet, a level of a different height, a
 * predicate that is not a heightmap's -- is answered with null, and the caller walks the
 * column itself as before.
 */
public final class GpuColumns {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Also let the CPU walk every column and compare; counts and logs the differences. */
    public static final boolean VERIFY = Boolean.getBoolean("c2me.gpu.verifyColumns");

    /** The answer for a column with no accepted block. */
    public static final int NONE = Integer.MIN_VALUE;

    /** Chunks decided ahead and kept per dimension; a consumed chunk keeps only its 2 KB height map. */
    private static final int CACHE_CHUNKS = Math.max(64, Integer.getInteger("c2me.gpu.fillAheadChunks", 16384));

    /**
     * How long a prefetch thread waits for more chunks to join its batch when the queue holds
     * fewer than a full one, unless a step is already waiting for one of them.
     */
    private static final long LINGER_NANOS = Math.max(0L, Long.getLong("c2me.gpu.fillLingerMicros", 1500L)) * 1000L;

    /**
     * Queued chunks a step takes along when it has to decide its own chunk: its dispatch
     * happens anyway, and the company costs the device less than their own dispatches would.
     */
    private static final int HITCHHIKE = Math.max(0, Math.min(15, Integer.getInteger("c2me.gpu.fillHitchhike", 3)));

    /**
     * How far around a scheduled chunk the fills are queued ahead of their own scheduling. A
     * structure step runs as soon as a worker is free, which is sooner than a dispatch takes,
     * so a fill queued at the step's scheduling was in flight when the step asked, and the step
     * waited for it; the chunks around it are scheduled next, and get their fills queued now.
     */
    private static final int PREDICT_RADIUS = Math.max(0, Math.min(8, Integer.getInteger("c2me.gpu.prefetchRadius", 0)));

    /** Whether chunks are decided ahead of the structure step that will ask for them. */
    private static final boolean PREFETCH = !"false".equalsIgnoreCase(System.getProperty("c2me.gpu.heightPrefetch", "true"));

    /**
     * Threads that block on the device so the workers do not: a prefetched chunk is decided
     * here while the structure step is still queued.
     */
    private static final ExecutorService PREFETCHERS = Executors.newFixedThreadPool(
            Math.max(1, Integer.getInteger("c2me.gpu.heightPrefetchThreads", 3)), runnable -> {
                Thread thread = new Thread(runnable, "C2ME GPU fill-ahead");
                thread.setDaemon(true);
                return thread;
            });

    private static final Map<CLFillProgram, Ahead> AHEAD = new ConcurrentHashMap<>();

    private static final AtomicLong answered = new AtomicLong();
    private static final AtomicLong declined = new AtomicLong();
    private static final AtomicLong dispatches = new AtomicLong();
    private static final AtomicLong dispatchNanos = new AtomicLong();
    private static final AtomicLong batchMembers = new AtomicLong();
    private static final AtomicLong singles = new AtomicLong();
    /** Batches a step started for its own chunk, and the time it spent in them. */
    private static final AtomicLong ownDispatches = new AtomicLong();
    private static final AtomicLong ownNanos = new AtomicLong();
    /** Times a step blocked on a dispatch in flight, and how long. */
    private static final AtomicLong waits = new AtomicLong();
    private static final AtomicLong waitNanos = new AtomicLong();
    private static final AtomicLong prefetched = new AtomicLong();
    private static final AtomicLong predicted = new AtomicLong();
    private static final AtomicLong promoted = new AtomicLong();
    private static final AtomicLong fillsTaken = new AtomicLong();
    private static final AtomicLong verified = new AtomicLong();
    private static final AtomicLong mismatches = new AtomicLong();
    private static final AtomicLong reported = new AtomicLong();

    private GpuColumns() {
    }

    /**
     * Which of the two height maps a heightmap predicate reads, or -1 for one it does not know.
     *
     * <p>Matched by identity against the predicates the heightmap types hold, which is how
     * vanilla passes them. Over the fill's states -- solid, air, water, lava -- motion blocking
     * with or without leaves is the same test, and blocking-or-fluid is the same as not-air.
     */
    public static int predicateId(Predicate<BlockState> predicate) {
        if (predicate == Heightmap.Types.WORLD_SURFACE_WG.isOpaque()
                || predicate == Heightmap.Types.WORLD_SURFACE.isOpaque()
                || predicate == Heightmap.Types.MOTION_BLOCKING.isOpaque()
                || predicate == Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque()) {
            return 0;
        }
        if (predicate == Heightmap.Types.OCEAN_FLOOR_WG.isOpaque()
                || predicate == Heightmap.Types.OCEAN_FLOOR.isOpaque()) {
            return 1;
        }
        return -1;
    }

    /**
     * The highest accepted block of a column.
     *
     * @return its y, {@link #NONE} when there is none, or null when the device cannot answer
     */
    public static Integer query(RandomState randomState, NoiseGeneratorSettings settings,
                                LevelHeightAccessor level, int x, int z, int predicate) {
        // Only a prefetch can create the dimension's state -- it needs the generator's fluid
        // picker -- and a query always follows the scheduling that prefetched.
        Ahead ahead = aheadFor(randomState, settings, level, null, null);
        if (ahead == null) return decline();
        Entry entry = ahead.entryOf(x >> 4, z >> 4, false);
        if (entry == null) return decline();
        answered.incrementAndGet();
        return entry.heights[predicate * 256 + ((x & 15) << 4 | (z & 15))];
    }

    /**
     * The blocks and cells decided ahead for a chunk, if they are still held; the blocks are
     * handed out once.
     */
    public static Entry take(RandomState randomState, int chunkX, int chunkZ, int[] beardData) {
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return null;
        Ahead ahead = AHEAD.get(program);
        if (ahead == null) return null;
        if (beardData != null) {
            Entry entry = ahead.beardEntryOf(chunkX, chunkZ, beardData);
            if (entry == null || !entry.takeCodes()) return null;
            beardFillsTaken.incrementAndGet();
            return entry;
        }
        // Queued but not started: this thread decides the chunk now rather than dispatching
        // its own fill and letting the prefetch repeat the work later.
        Entry entry = ahead.has(chunkX, chunkZ) ? ahead.entryOf(chunkX, chunkZ, false) : null;
        if (entry == null || !entry.takeCodes()) return null;
        fillsTaken.incrementAndGet();
        return entry;
    }

    private static final AtomicLong beardPrefetched = new AtomicLong();
    private static final AtomicLong beardFillsTaken = new AtomicLong();

    /**
     * Starts deciding a chunk's blocks with its structure beard, from the references step,
     * which is the first that knows the pieces; the noise step two steps later takes the
     * result, or waits for the one dispatch in flight.
     *
     * @param beardData the pieces and junctions as the fill kernel reads them
     */
    public static void prefetchBeard(RandomState randomState, int chunkX, int chunkZ, int[] beardData,
                                     int pieces, int junctions) {
        if (!PREFETCH || !Config.deviceColumns) return;
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return;
        Ahead ahead = AHEAD.get(program);
        if (ahead == null) return;
        if (ahead.reserveBeard(chunkX, chunkZ, beardData, pieces, junctions)) {
            beardPrefetched.incrementAndGet();
            ahead.pendingBeard.add(ChunkPos.asLong(chunkX, chunkZ));
            PREFETCHERS.execute(ahead::drain);
        }
    }

    /**
     * Starts deciding a chunk before its structure step runs.
     *
     * <p>Called from the scheduler's thread when the step is queued, so nothing here may
     * block: the work goes to the prefetch threads, and the query that arrives later joins the
     * same future. Anything that would make the query decline makes this return quietly.
     */
    public static void prefetch(ServerLevel level, ChunkPos pos) {
        if (!PREFETCH || !Config.deviceColumns) return;
        if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator)) return;
        RandomState randomState = level.getChunkSource().randomState();
        Aquifer.FluidPicker picker = ((com.ishland.c2me.opts.accel.gpu.mixin.access.INoiseBasedChunkGeneratorAccess) generator)
                .c2me$globalFluidPicker().get();
        MultiNoiseBiomeSource source = generator.getBiomeSource() instanceof MultiNoiseBiomeSource multi ? multi : null;
        Ahead ahead = aheadFor(randomState, generator.generatorSettings().value(), level, picker, source);
        if (ahead == null) return;
        boolean queued = false;
        long key = ChunkPos.asLong(pos.x, pos.z);
        Ahead.Slot slot = ahead.entries.get(key);
        if (slot == null) {
            prefetched.incrementAndGet();
            ahead.reserve(pos.x, pos.z);
            ahead.pending.add(key);
            queued = true;
        } else if (!slot.claimed.get() && !slot.future.isDone()) {
            // Queued by a prediction and not yet started: its turn comes now.
            promoted.incrementAndGet();
            ahead.pending.add(key);
            queued = true;
        }
        int r = PREDICT_RADIUS;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx == 0 && dz == 0) continue;
                int cx = pos.x + dx;
                int cz = pos.z + dz;
                if (ahead.has(cx, cz)) continue;
                predicted.incrementAndGet();
                ahead.reserve(cx, cz);
                ahead.predicted.add(ChunkPos.asLong(cx, cz));
                queued = true;
            }
        }
        if (queued) PREFETCHERS.execute(ahead::drain);
    }

    /**
     * The future of a chunk's fill decided ahead -- the structure step's, or the one with the
     * beard -- for work that follows it; null when none is queued.
     */
    public static CompletableFuture<Entry> fillFuture(RandomState randomState, int chunkX, int chunkZ, boolean beard) {
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return null;
        Ahead ahead = AHEAD.get(program);
        if (ahead == null) return null;
        Ahead.Slot slot = ahead.entries.get(ChunkPos.asLong(chunkX, chunkZ));
        if (slot == null) return null;
        return beard ? slot.beardFuture : slot.future;
    }

    /** The chunk's structure-step decision if it is already made; never waits. */
    public static Entry peekEntry(RandomState randomState, int chunkX, int chunkZ) {
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return null;
        Ahead ahead = AHEAD.get(program);
        if (ahead == null) return null;
        return ahead.peek(chunkX, chunkZ);
    }

    /** Runs work on the prefetch threads, which may block on the device. */
    public static void execute(Runnable task) {
        PREFETCHERS.execute(task);
    }

    private static Ahead aheadFor(RandomState randomState, NoiseGeneratorSettings settings,
                                  LevelHeightAccessor level, Aquifer.FluidPicker picker,
                                  MultiNoiseBiomeSource biomeSource) {
        if (!Config.deviceColumns) return null;
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return null;
        CLFillProgram.Shape shape = program.shape();
        if (!shape.deviceCells() || !shape.aquifers()) return null;
        // The walk is over the settings clamped to the level, exactly as vanilla clamps them
        // for the chunk; a level of another height would be asking a different question.
        NoiseSettings clamped = settings.noiseSettings().clampToHeightAccessor(level);
        if (clamped.minY() != shape.noiseMinY() || clamped.height() != shape.noiseHeight()
                || clamped.getCellWidth() != shape.cellWidth() || clamped.getCellHeight() != shape.cellHeight()) {
            return null;
        }
        Ahead ahead = AHEAD.get(program);
        if (ahead == null) {
            if (picker == null) return null;
            PositionalRandomFactory aquiferRandom = randomState.aquiferRandom();
            if (!(aquiferRandom instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory)) {
                return null;
            }
            IXoroshiroFactoryAccess seed = (IXoroshiroFactoryAccess) aquiferRandom;
            long[] seeds = new long[CLFillProgram.SEEDS];
            seeds[2] = seed.c2me$seedLo();
            seeds[3] = seed.c2me$seedHi();
            // The ore random too: the blocks are the noise step's, veins included.
            PositionalRandomFactory ore = randomState.oreRandom();
            if (settings.oreVeinsEnabled()) {
                if (!(ore instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory)) return null;
                IXoroshiroFactoryAccess oreSeed = (IXoroshiroFactoryAccess) ore;
                seeds[0] = oreSeed.c2me$seedLo();
                seeds[1] = oreSeed.c2me$seedHi();
            }
            // The statuses seeded into the CPU aquifer cache must be the generator's own two
            // objects: the optimised aquifer compares them by reference, and equal copies made
            // every cell look different from its neighbours -- 936,028 fluid ticks scheduled
            // that vanilla would not schedule, in one measured region.
            ahead = AHEAD.computeIfAbsent(program, unused -> new Ahead(program, seeds, aquiferRandom,
                    settings.defaultFluid(), picker.computeFluid(0, Integer.MAX_VALUE / 2, 0),
                    picker.computeFluid(0, Integer.MIN_VALUE / 2, 0), biomeSource));
        }
        return ahead;
    }

    private static Integer decline() {
        declined.incrementAndGet();
        return null;
    }

    /** Records one comparison between the device's answer and the CPU's. */
    public static void recordVerification(int x, int z, int predicate, int device, OptionalInt cpu) {
        verified.incrementAndGet();
        int expected = cpu.isPresent() ? cpu.getAsInt() - 1 : NONE;
        if (expected == device) return;
        mismatches.incrementAndGet();
        if (reported.getAndIncrement() < 16) {
            LOGGER.error("GPU/CPU height mismatch at ({}, {}) predicate {}: gpu {} cpu {}",
                    x, z, predicate, device == NONE ? "none" : device,
                    cpu.isPresent() ? cpu.getAsInt() - 1 : "none");
        }
    }

    public static String describe() {
        long n = answered.get();
        long d = declined.get();
        long k = dispatches.get();
        if (n + d + k == 0) return "";
        StringBuilder sb = new StringBuilder(String.format(
                "; height queries: %d on GPU, %d on CPU", n, d));
        if (k > 0) {
            sb.append(String.format(", %d fill dispatches ahead (%.0f us each, %.1f chunks per dispatch, %d single, %d chunks prefetched), %d fills taken by the noise step, %d decided with a beard, %d taken",
                    k, dispatchNanos.get() / (double) k / 1000.0,
                    batchMembers.get() / (double) Math.max(1, dispatches.get()),
                    singles.get(), prefetched.get(), fillsTaken.get(), beardPrefetched.get(), beardFillsTaken.get()));
            sb.append(String.format("; steps: %d own dispatches (%.0f us each), %d waits on a dispatch in flight (%.0f us each); predicted %d, promoted %d",
                    ownDispatches.get(), ownNanos.get() / (double) Math.max(1, ownDispatches.get()) / 1000.0,
                    waits.get(), waitNanos.get() / (double) Math.max(1, waits.get()) / 1000.0,
                    predicted.get(), promoted.get()));
        }
        if (VERIFY) {
            sb.append(String.format("; height verification: %d compared, %d differ",
                    verified.get(), mismatches.get()));
        }
        return sb.toString();
    }

    /** The biomes decided ahead for a chunk, as table indices per quart, or null. */
    public static int[] takeBiomes(RandomState randomState, int chunkX, int chunkZ) {
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return null;
        Ahead ahead = AHEAD.get(program);
        if (ahead == null) return null;
        Entry entry = ahead.has(chunkX, chunkZ) ? ahead.entryOf(chunkX, chunkZ, false) : null;
        return entry == null ? null : entry.biomes;
    }

    /** One chunk decided ahead: its height maps, and -- until the noise step takes them -- its blocks and cells. */
    public static final class Entry {
        /** 256 not-air heights, then 256 solid heights, as block y; {@link #NONE} for none. */
        final int[] heights;
        private volatile byte[] codes;
        private final int[] cells;
        /** Table index per quart, or null when the biome table was not yet in place. */
        final int[] biomes;

        Entry(int[] heights, byte[] codes, int[] cells, int[] biomes) {
            this.heights = heights;
            this.codes = codes;
            this.cells = cells;
            this.biomes = biomes;
        }

        /** The chunk's blocks, once. */
        public byte[] codes() {
            return this.codes;
        }

        /** Four ints per aquifer cell, as the fill program lays them out. */
        public int[] cells() {
            return this.cells;
        }

        /** Table index per quart, as the biome step reads them, or null. */
        public int[] biomes() {
            return this.biomes;
        }

        private synchronized boolean takeCodes() {
            if (this.codes == null) return false;
            return true;
        }

        /** Called by the noise step after it has used the blocks. */
        public void release() {
            this.codes = null;
        }
    }

    /** One dimension's chunks decided ahead. */
    private static final class Ahead {
        private final CLFillProgram program;
        private final long[] seeds;
        private final PositionalRandomFactory aquiferRandom;
        private final BlockState defaultFluid;
        private final Aquifer.FluidStatus sharedWater;
        private final Aquifer.FluidStatus sharedLava;
        /** The dimension's biome source, for uploading its table before the first batch; may be null. */
        private final MultiNoiseBiomeSource biomeSource;
        private final Map<Long, Slot> entries = new ConcurrentHashMap<>();
        /** Chunks queued for a prefetch, without and with a beard; a drain takes a batch. */
        final ConcurrentLinkedQueue<Long> pending = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Long> pendingBeard = new ConcurrentLinkedQueue<>();
        /** Chunks queued by a prediction, behind everything a step is known to need. */
        final ConcurrentLinkedQueue<Long> predicted = new ConcurrentLinkedQueue<>();

        /**
         * One prefetch thread's turn: up to {@link CLFillProgram#MAX_MEMBERS} queued chunks in
         * one dispatch. Beard jobs first, since their noise step is two steps away; then the
         * structure step's, skipping any a step has claimed for itself meanwhile.
         */
        void drain() {
            int max = CLFillProgram.MAX_MEMBERS;
            java.util.List<Long> keys = new java.util.ArrayList<>(max);
            java.util.List<Slot> slots = new java.util.ArrayList<>(max);
            java.util.List<Boolean> withBeard = new java.util.ArrayList<>(max);
            collect(keys, slots, withBeard, max);
            if (keys.isEmpty()) return;
            // A queue that holds less than a batch is usually one being filled: the scheduler
            // queues structure steps by the hundred. Waiting a moment for company makes the
            // batches whole, unless a step is already blocked on one of these chunks.
            if (keys.size() < max && LINGER_NANOS > 0L) {
                long until = System.nanoTime() + LINGER_NANOS;
                while (keys.size() < max && System.nanoTime() < until && !anyWaited(slots)) {
                    java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                    collect(keys, slots, withBeard, max);
                }
            }
            runBatch(keys, slots, withBeard);
            if (!this.pending.isEmpty() || !this.pendingBeard.isEmpty() || !this.predicted.isEmpty()) {
                PREFETCHERS.execute(this::drain);
            }
        }

        /**
         * Takes queued chunks into a batch: beard jobs first, since their noise step is two
         * steps away; then the structure step's, skipping any a step has claimed meanwhile.
         */
        private void collect(java.util.List<Long> keys, java.util.List<Slot> slots,
                             java.util.List<Boolean> withBeard, int max) {
            Long key;
            while (keys.size() < max && (key = this.pendingBeard.poll()) != null) {
                Slot slot = this.entries.get(key);
                if (slot == null || slot.beardFuture == null) continue;
                keys.add(key);
                slots.add(slot);
                withBeard.add(Boolean.TRUE);
            }
            while (keys.size() < max && (key = this.pending.poll()) != null) {
                Slot slot = this.entries.get(key);
                if (slot == null || !slot.claimed.compareAndSet(false, true)) continue;
                keys.add(key);
                slots.add(slot);
                withBeard.add(Boolean.FALSE);
            }
            while (keys.size() < max && (key = this.predicted.poll()) != null) {
                Slot slot = this.entries.get(key);
                if (slot == null || !slot.claimed.compareAndSet(false, true)) continue;
                keys.add(key);
                slots.add(slot);
                withBeard.add(Boolean.FALSE);
            }
        }

        private static boolean anyWaited(java.util.List<Slot> slots) {
            for (Slot slot : slots) {
                if (slot.waited) return true;
            }
            return false;
        }

        /** One dispatch for the batch; completes every member's future and keeps the books. */
        private Entry[] runBatch(java.util.List<Long> keys, java.util.List<Slot> slots,
                                 java.util.List<Boolean> withBeard) {
            Entry[] results = null;
            try {
                results = computeBatch(keys, slots, withBeard);
            } catch (Throwable t) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("Deciding chunks ahead on the GPU failed; their steps fall back to the CPU", t);
                }
            }
            if (keys.size() == 1) singles.incrementAndGet();
            for (int i = 0; i < keys.size(); i++) {
                Entry entry = results != null ? results[i] : null;
                Slot slot = slots.get(i);
                if (withBeard.get(i)) {
                    slot.beardFuture.complete(entry);
                } else {
                    slot.future.complete(entry);
                    finish(keys.get(i), slot, entry);
                }
            }
            return results;
        }

        /** The bookkeeping of a decided chunk: kept in order for eviction, or dropped. */
        private void finish(long key, Slot slot, Entry entry) {
            if (entry == null) {
                this.entries.remove(key, slot);
            } else {
                this.order.add(key);
                while (this.entries.size() > CACHE_CHUNKS) {
                    Long oldest = this.order.poll();
                    if (oldest == null) break;
                    this.entries.remove(oldest);
                }
            }
        }

        private Entry[] computeBatch(java.util.List<Long> keys, java.util.List<Slot> slots,
                                     java.util.List<Boolean> withBeard) {
            CLFillProgram.Shape shape = this.program.shape();
            int n = keys.size();
            int[] params = new int[CLFillProgram.PARAMS * n];
            boolean anyBeard = withBeard.contains(Boolean.TRUE);
            int[] beards = anyBeard ? new int[CLFillProgram.BEARD_STRIDE * n] : null;
            for (int i = 0; i < n; i++) {
                int chunkX = ChunkPos.getX(keys.get(i));
                int chunkZ = ChunkPos.getZ(keys.get(i));
                int at = i * CLFillProgram.PARAMS;
                params[at] = chunkX << 4;
                params[at + 1] = chunkZ << 4;
                params[at + 2] = chunkX - 1;
                params[at + 3] = Mth.floorDiv(shape.noiseMinY(), 12) - 1;
                params[at + 4] = chunkZ - 1;
                if (withBeard.get(i)) {
                    Slot slot = slots.get(i);
                    params[at + 5] = slot.beardPieces;
                    params[at + 6] = slot.beardJunctions;
                    System.arraycopy(slot.beardData, 0, beards, i * CLFillProgram.BEARD_STRIDE, CLFillProgram.BEARD_STRIDE);
                }
            }
            int blocks = shape.blocks();
            int cellInts = Math.max(1, shape.cells()) * 4;
            int quarts = shape.quarts();
            byte[] codes = new byte[blocks * n];
            int[] cells = new int[cellInts * n];
            ensureBiomeTable();
            boolean biomes = shape.biomes() && this.program.hasBiomeTable();
            int[] biomesOut = biomes ? new int[quarts * n] : null;
            long began = System.nanoTime();
            this.program.evaluateBatch(n, params, this.seeds, beards, codes, cells, biomesOut);
            dispatches.incrementAndGet();
            dispatchNanos.addAndGet(System.nanoTime() - began);
            batchMembers.addAndGet(n);
            Entry[] out = new Entry[n];
            for (int i = 0; i < n; i++) {
                byte[] c = java.util.Arrays.copyOfRange(codes, i * blocks, (i + 1) * blocks);
                int[] cc = java.util.Arrays.copyOfRange(cells, i * cellInts, (i + 1) * cellInts);
                if (withBeard.get(i)) {
                    out[i] = new Entry(null, c, cc, null);
                    continue;
                }
                int[] b = biomesOut != null ? java.util.Arrays.copyOfRange(biomesOut, i * quarts, (i + 1) * quarts) : null;
                AquiferCellCache.seed(this.aquiferRandom, cc, this.defaultFluid, this.sharedWater, this.sharedLava);
                out[i] = new Entry(heightsOf(c, shape), c, cc, b);
            }
            return out;
        }

        /**
         * One chunk's place in the cache: a future for its entry, and who is computing it.
         *
         * <p>A prefetch is queued behind every other prefetch, and with a pregenerator driving
         * the front the queue runs thousands deep. A step that needs the chunk before its turn
         * comes must not wait for the queue; it claims the slot and computes the chunk itself,
         * and the queued prefetch finds the slot claimed and does nothing. Whoever claims it
         * completes the future; everyone else waits on that, which is at most one dispatch.
         */
        private static final class Slot {
            final CompletableFuture<Entry> future = new CompletableFuture<>();
            final java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
            /**
             * The chunk's blocks decided again with its structure beard, once the references
             * step knows the pieces; null until that prefetch is queued. A chunk with pieces
             * cannot use the blocks decided at the structure step, and used to be filled twice.
             */
            volatile CompletableFuture<Entry> beardFuture;
            volatile int[] beardData;
            volatile int beardPieces;
            volatile int beardJunctions;
            /** Set by a step blocked on one of the slot's futures; a lingering batch stops waiting. */
            volatile boolean waited;
        }
        /** Insertion order, for eviction; a chunk is asked about while its front passes. */
        private final ConcurrentLinkedQueue<Long> order = new ConcurrentLinkedQueue<>();

        Ahead(CLFillProgram program, long[] seeds, PositionalRandomFactory aquiferRandom,
              BlockState defaultFluid, Aquifer.FluidStatus sharedWater, Aquifer.FluidStatus sharedLava,
              MultiNoiseBiomeSource biomeSource) {
            this.program = program;
            this.seeds = seeds;
            this.aquiferRandom = aquiferRandom;
            this.defaultFluid = defaultFluid;
            this.sharedWater = sharedWater;
            this.sharedLava = sharedLava;
            this.biomeSource = biomeSource;
        }

        /**
         * Uploads the biome table if the biome step has not yet: a chunk decided without it
         * carries no biomes, and neither its biome step nor the surfaces around it can use it.
         */
        private void ensureBiomeTable() {
            if (this.biomeSource == null || this.program.hasBiomeTable() || !this.program.shape().biomes()) return;
            try {
                GpuBiomes.tableFor(this.program, this.biomeSource);
            } catch (Throwable t) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("Biome table could not be uploaded ahead; the biome step uploads it", t);
                }
            }
        }

        boolean has(int chunkX, int chunkZ) {
            return this.entries.containsKey(ChunkPos.asLong(chunkX, chunkZ));
        }

        /** Reserves a slot for a prefetch; the queued task will claim it if nobody else has. */
        void reserve(int chunkX, int chunkZ) {
            this.entries.putIfAbsent(ChunkPos.asLong(chunkX, chunkZ), new Slot());
        }

        /** Queues the beard decision of a chunk; false if one is already queued or done. */
        boolean reserveBeard(int chunkX, int chunkZ, int[] beardData, int pieces, int junctions) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            Slot slot = this.entries.get(key);
            if (slot == null) {
                Slot fresh = new Slot();
                slot = this.entries.putIfAbsent(key, fresh);
                if (slot == null) slot = fresh;
            }
            synchronized (slot) {
                if (slot.beardFuture != null) return false;
                slot.beardData = beardData;
                slot.beardPieces = pieces;
                slot.beardJunctions = junctions;
                slot.beardFuture = new CompletableFuture<>();
            }
            return true;
        }

        /** Decides a chunk with its beard on the prefetch thread; completes the slot's future. */
        void computeBeard(int chunkX, int chunkZ) {
            Slot slot = this.entries.get(ChunkPos.asLong(chunkX, chunkZ));
            if (slot == null) return;
            CompletableFuture<Entry> future = slot.beardFuture;
            if (future == null) return;
            Entry entry = null;
            try {
                entry = compute(chunkX, chunkZ, slot.beardData, slot.beardPieces, slot.beardJunctions);
            } catch (Throwable t) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("Deciding a chunk with its beard on the GPU failed; the noise step fills it", t);
                }
            } finally {
                future.complete(entry);
            }
        }

        /**
         * The chunk's blocks decided with this beard, waiting for the dispatch in flight if
         * there is one; null when no such decision was queued or the beard differs.
         */
        Entry beardEntryOf(int chunkX, int chunkZ, int[] beardData) {
            Slot slot = this.entries.get(ChunkPos.asLong(chunkX, chunkZ));
            if (slot == null) return null;
            CompletableFuture<Entry> future = slot.beardFuture;
            if (future == null) return null;
            if (!java.util.Arrays.equals(slot.beardData, beardData)) return null;
            Entry ready = future.getNow(null);
            if (ready != null) return ready;
            slot.waited = true;
            long began = System.nanoTime();
            try {
                return future.get(30, TimeUnit.SECONDS);
            } catch (Throwable t) {
                return null;
            } finally {
                waits.incrementAndGet();
                waitNanos.addAndGet(System.nanoTime() - began);
            }
        }

        /** The entry if it is already decided; never computes and never waits. */
        Entry peek(int chunkX, int chunkZ) {
            Slot slot = this.entries.get(ChunkPos.asLong(chunkX, chunkZ));
            return slot == null ? null : slot.future.getNow(null);
        }

        /**
         * The chunk's entry: claims the slot and computes if nobody has, waits for the one
         * dispatch in flight if somebody has, or returns what is already decided.
         *
         * @param queued true for the prefetch task: if the slot is already claimed it does
         *               nothing rather than wait, since the claimant is answering whoever needs it
         */
        Entry entryOf(int chunkX, int chunkZ, boolean queued) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            Slot slot = this.entries.get(key);
            if (slot == null) {
                Slot fresh = new Slot();
                slot = this.entries.putIfAbsent(key, fresh);
                if (slot == null) slot = fresh;
            }
            if (slot.claimed.compareAndSet(false, true)) {
                // The step decides the chunk itself rather than waiting for the queue, and
                // takes a few queued chunks along: its dispatch happens either way.
                java.util.List<Long> keys = new java.util.ArrayList<>(1 + HITCHHIKE);
                java.util.List<Slot> slots = new java.util.ArrayList<>(1 + HITCHHIKE);
                java.util.List<Boolean> withBeard = new java.util.ArrayList<>(1 + HITCHHIKE);
                keys.add(key);
                slots.add(slot);
                withBeard.add(Boolean.FALSE);
                if (HITCHHIKE > 0) collect(keys, slots, withBeard, 1 + HITCHHIKE);
                long began = System.nanoTime();
                Entry[] results = runBatch(keys, slots, withBeard);
                ownDispatches.incrementAndGet();
                ownNanos.addAndGet(System.nanoTime() - began);
                return results != null ? results[0] : null;
            }
            if (queued) return slot.future.getNow(null);
            Entry ready = slot.future.getNow(null);
            if (ready != null) return ready;
            slot.waited = true;
            long began = System.nanoTime();
            try {
                return slot.future.get(30, TimeUnit.SECONDS);
            } catch (Throwable t) {
                return null;
            } finally {
                waits.incrementAndGet();
                waitNanos.addAndGet(System.nanoTime() - began);
            }
        }

        private Entry compute(int chunkX, int chunkZ) {
            return compute(chunkX, chunkZ, null, 0, 0);
        }

        /**
         * @param beard the structure beard to fill with, or null for the structure step's
         *              decision, whose heights the height queries need and whose cells seed
         *              the aquifer cache
         */
        private Entry compute(int chunkX, int chunkZ, int[] beard, int pieces, int junctions) {
            CLFillProgram.Shape shape = this.program.shape();
            int[] params = new int[CLFillProgram.PARAMS];
            params[0] = chunkX << 4;
            params[1] = chunkZ << 4;
            // The aquifer grid of the chunk, as NoiseBasedAquifer lays it out: one cell beyond
            // the chunk on each side, one cell row beyond the noise range.
            params[2] = chunkX - 1;
            params[3] = Mth.floorDiv(shape.noiseMinY(), 12) - 1;
            params[4] = chunkZ - 1;
            // The beard's piece and junction counts, which the kernel reads it by.
            params[5] = beard != null ? pieces : 0;
            params[6] = beard != null ? junctions : 0;
            byte[] codes = new byte[shape.blocks()];
            int[] cells = new int[Math.max(1, shape.cells()) * 4];
            ensureBiomeTable();
            int[] biomes = shape.biomes() && this.program.hasBiomeTable() && beard == null ? new int[shape.quarts()] : null;
            long began = System.nanoTime();
            this.program.evaluate(params, this.seeds, null, beard, codes, null, cells, biomes);
            dispatches.incrementAndGet();
            batchMembers.incrementAndGet();
            dispatchNanos.addAndGet(System.nanoTime() - began);
            if (beard != null) {
                // The cells and the heights of the beard-free decision stand; only the blocks
                // are this decision's.
                return new Entry(null, codes, cells, null);
            }
            // The cells go to the CPU aquifer cache now: the carvers probe the aquifer for
            // every block they carve, and without this they would compute what the device
            // just did.
            AquiferCellCache.seed(this.aquiferRandom, cells, this.defaultFluid, this.sharedWater, this.sharedLava);
            return new Entry(heightsOf(codes, shape), codes, cells, biomes);
        }

        /**
         * The two worldgen height maps from the blocks: per column the highest block that is
         * not air, and the highest that is solid -- what vanilla's column walk would find, and
         * what the fill's own heightmap scan finds.
         */
        private static int[] heightsOf(byte[] codes, CLFillProgram.Shape shape) {
            int height = shape.fillHeight();
            int minY = shape.fillMinY();
            int[] heights = new int[512];
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int column = (x * 16 + z) * height;
                    int surface = NONE;
                    int floor = NONE;
                    for (int iy = height - 1; iy >= 0; iy--) {
                        int state = codes[column + iy] & 15;
                        if (state == 1) continue;   // air
                        if (surface == NONE) surface = minY + iy;
                        // 2 water, 3 lava; everything else is a solid block
                        if (state != 2 && state != 3) {
                            floor = minY + iy;
                            break;
                        }
                    }
                    heights[x << 4 | z] = surface;
                    heights[256 + (x << 4 | z)] = floor;
                }
            }
            return heights;
        }
    }
}
