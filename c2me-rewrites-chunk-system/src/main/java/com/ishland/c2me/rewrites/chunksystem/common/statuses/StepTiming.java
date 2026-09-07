package com.ishland.c2me.rewrites.chunksystem.common.statuses;

import net.minecraft.world.level.chunk.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Wall time spent in each generation step, off unless asked for.
 *
 * <p>Answers one question the GPU work kept running into: what share of chunk generation is the
 * density-function evaluation that the GPU could take over. Every projection about GPU batching
 * is bounded by that share, and it was being guessed at.
 *
 * <p>Times are summed across worker threads, so the total exceeds wall-clock by roughly the
 * worker count. Only the ratios matter here.
 *
 * <p>Enable with -Dc2me.debug.stepTiming=true, then run "c2me stepTiming" -- or read the dump
 * printed at shutdown.
 */
public final class StepTiming {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME StepTiming");

    public static final boolean ENABLED = Boolean.getBoolean("c2me.debug.stepTiming");

    private static final Map<ChunkStatus, AtomicLong> NANOS = new ConcurrentHashMap<>();
    private static final Map<ChunkStatus, AtomicLong> COUNTS = new ConcurrentHashMap<>();

    private StepTiming() {
    }

    public static void record(ChunkStatus status, long nanos) {
        NANOS.computeIfAbsent(status, unused -> new AtomicLong()).addAndGet(nanos);
        COUNTS.computeIfAbsent(status, unused -> new AtomicLong()).incrementAndGet();
    }

    private static final Map<String, AtomicLong> PHASE_NANOS = new ConcurrentHashMap<>();
    private static final Map<String, AtomicLong> PHASE_COUNTS = new ConcurrentHashMap<>();

    /**
     * Which step the calling thread is running, so a phase can say which one it belongs to.
     *
     * <p>Needed because the interesting call sites are shared. {@code getStartForStructure} is
     * called from structure_starts and from structure_references alike, and a phase table that
     * added the two together would answer neither question.
     */
    private static final ThreadLocal<ChunkStatus> CURRENT_STEP = new ThreadLocal<>();

    /** Returns the previous value, to be handed back to {@link #exitStep}. */
    public static ChunkStatus enterStep(ChunkStatus status) {
        if (!ENABLED) return null;
        ChunkStatus previous = CURRENT_STEP.get();
        CURRENT_STEP.set(status);
        return previous;
    }

    public static void exitStep(ChunkStatus previous) {
        if (!ENABLED) return;
        if (previous == null) CURRENT_STEP.remove();
        else CURRENT_STEP.set(previous);
    }

    /**
     * Time inside a named part of a step, for splitting a step that turns out to dominate.
     *
     * <p>A step-level total says where to look, not what to do. structure_starts came out at
     * 48.6% of generation on a heavily modded pack, which is a question rather than an answer:
     * vanilla walks every registered structure set per chunk, and the cost could be the walk,
     * the placement test, or the structures that actually generate. Those have completely
     * different fixes.
     *
     * <p>Phases are expected to be disjoint; where one nests inside another the caller is
     * responsible for saying so in the name, because the percentages are shares of their sum.
     */
    public static void recordPhase(String phase, long nanos) {
        ChunkStatus step = CURRENT_STEP.get();
        String key = (step == null ? "(no step)" : step.toString()) + " / " + phase;
        PHASE_NANOS.computeIfAbsent(key, unused -> new AtomicLong()).addAndGet(nanos);
        PHASE_COUNTS.computeIfAbsent(key, unused -> new AtomicLong()).incrementAndGet();
    }

    /**
     * How often a terrain-height query repeats one the same thread just answered.
     *
     * <p>Asked before building a cache, not after. Profiling put 26.6% of all worker CPU in
     * {@code getBaseHeight} called from structure placement -- it walks a density column computing
     * full block states, aquifer fluid included, to find the ground for a structure that is then
     * rejected two times in three. The function is pure in (x, z, heightmap, seed), so a memo is
     * parity-exact; whether it is *worth* anything depends entirely on whether the queries repeat,
     * and that is a fact about the pack, not something to assume.
     *
     * <p>Modelled with a small per-thread LRU so the answer describes a cache someone would
     * actually build, rather than an unbounded map that would report a flattering number.
     */
    private static final int REUSE_WINDOW = 64;

    private static final ThreadLocal<java.util.LinkedHashMap<Long, Boolean>> RECENT_QUERIES =
            ThreadLocal.withInitial(() -> new java.util.LinkedHashMap<>(REUSE_WINDOW * 2, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                    return size() > REUSE_WINDOW;
                }
            });

    private static final AtomicLong HEIGHT_QUERIES = new AtomicLong();
    private static final AtomicLong HEIGHT_REPEATS = new AtomicLong();

    public static void recordHeightQuery(long key) {
        if (!ENABLED) return;
        HEIGHT_QUERIES.incrementAndGet();
        if (RECENT_QUERIES.get().put(key, Boolean.TRUE) != null) HEIGHT_REPEATS.incrementAndGet();
    }

    // ------------------------------------------------------------------------------------
    // How much of a chunk's life is work, and how much is waiting for its neighbours.
    //
    // Every CPU saving of this round shrank the work and left the wall clock where it was, so
    // the question is what a chunk is doing between its steps. This records, per chunk, when
    // its first generation step started, when its last one ended, and how long its steps ran
    // for; the ratio of the first two to the third says whether a chunk is held up by its own
    // work or by the shape of the front around it.

    private static final Map<Long, long[]> CHUNK_SPANS = new ConcurrentHashMap<>();
    private static final AtomicLong SPAN_CHUNKS = new AtomicLong();
    private static final AtomicLong SPAN_LATENCY = new AtomicLong();
    private static final AtomicLong SPAN_WORK = new AtomicLong();
    private static final AtomicLong SPAN_STEPS = new AtomicLong();
    /** Latency histogram, in buckets of 100 ms up to 6.4 s. */
    private static final AtomicLong[] SPAN_BUCKETS = new AtomicLong[65];

    static {
        for (int i = 0; i < SPAN_BUCKETS.length; i++) SPAN_BUCKETS[i] = new AtomicLong();
    }

    /** Called with a step's own duration, once it has finished, for the chunk it ran on. */
    public static void recordChunkStep(long chunkKey, ChunkStatus status, long began, long ended) {
        if (!ENABLED) return;
        long[] span = CHUNK_SPANS.computeIfAbsent(chunkKey, unused -> new long[]{began, 0L, 0L, 0L});
        synchronized (span) {
            if (began < span[0]) span[0] = began;
            if (ended > span[1]) span[1] = ended;
            span[2] += ended - began;
            span[3]++;
        }
        // The last generation step a chunk takes before it is full; after it nothing else runs.
        if (status == ChunkStatus.SPAWN) {
            long[] done = CHUNK_SPANS.remove(chunkKey);
            if (done == null) return;
            long latency = done[1] - done[0];
            SPAN_CHUNKS.incrementAndGet();
            SPAN_LATENCY.addAndGet(latency);
            SPAN_WORK.addAndGet(done[2]);
            SPAN_STEPS.addAndGet(done[3]);
            int bucket = (int) Math.min(SPAN_BUCKETS.length - 1, latency / 100_000_000L);
            SPAN_BUCKETS[bucket].incrementAndGet();
        }
    }

    private static void dumpSpans() {
        long n = SPAN_CHUNKS.get();
        if (n == 0) return;
        double latency = SPAN_LATENCY.get() / (double) n / 1_000_000.0;
        double work = SPAN_WORK.get() / (double) n / 1_000_000.0;
        LOGGER.info(String.format(
                "chunk lifetimes: %d chunks, %.0f ms from first step to last, %.1f ms of steps in %.1f steps"
                        + " -- %.0f%% of a chunk's life is waiting",
                n, latency, work, SPAN_STEPS.get() / (double) n,
                100.0 * (1.0 - work / Math.max(0.001, latency))));
        StringBuilder sb = new StringBuilder("  latency distribution (100 ms buckets):");
        long seen = 0;
        for (int i = 0; i < SPAN_BUCKETS.length; i++) {
            long c = SPAN_BUCKETS[i].get();
            if (c == 0) continue;
            seen += c;
            sb.append(String.format("%n    %5.1f s  %6d  %5.1f%% cumulative",
                    i / 10.0, c, 100.0 * seen / n));
        }
        LOGGER.info("{}", sb);
    }
    public static void dump() {
        if (!ENABLED) return;
        dumpSpans();
        if (NANOS.isEmpty()) return;
        long total = NANOS.values().stream().mapToLong(AtomicLong::get).sum();
        LOGGER.info("generation step timing ({} total across workers):", format(total));
        NANOS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                .forEach(entry -> {
                    long nanos = entry.getValue().get();
                    long count = COUNTS.get(entry.getKey()).get();
                    // Built with String.format and logged as one argument: SLF4J's {} takes no
                    // width or precision, so mixing the two silently prints the format specifiers.
                    LOGGER.info(String.format("  %-32s %9s  %5.1f%%   %6d chunks, %9s each",
                            entry.getKey(), format(nanos), 100.0 * nanos / total,
                            count, format(count == 0 ? 0 : nanos / count)));
                });
        dumpPhases(LOGGER);
        long queries = HEIGHT_QUERIES.get();
        if (queries > 0) {
            long repeats = HEIGHT_REPEATS.get();
            LOGGER.info(String.format(
                    "height queries: %d, of which %d repeat one seen in the last %d on the same "
                            + "thread (%.1f%% -- the hit rate a memo of that size would get)",
                    queries, repeats, REUSE_WINDOW, 100.0 * repeats / queries));
        }
    }

    /** Appended by {@link #dump()}; separate because phases are opt-in per step. */
    private static void dumpPhases(Logger logger) {
        if (PHASE_NANOS.isEmpty()) return;
        long total = PHASE_NANOS.values().stream().mapToLong(AtomicLong::get).sum();
        logger.info("step phase timing ({} total across workers):", format(total));
        PHASE_NANOS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                .forEach(entry -> {
                    long nanos = entry.getValue().get();
                    long count = PHASE_COUNTS.get(entry.getKey()).get();
                    logger.info(String.format("  %-52s %9s  %5.1f%%   %9d calls, %9s each",
                            entry.getKey(), format(nanos), 100.0 * nanos / total,
                            count, format(count == 0 ? 0 : nanos / count)));
                });
    }

    private static String format(long nanos) {
        if (nanos >= 1_000_000_000L) return String.format("%.2f s", nanos / 1e9);
        if (nanos >= 1_000_000L) return String.format("%.1f ms", nanos / 1e6);
        if (nanos >= 1_000L) return String.format("%.1f us", nanos / 1e3);
        return nanos + " ns";
    }
}
