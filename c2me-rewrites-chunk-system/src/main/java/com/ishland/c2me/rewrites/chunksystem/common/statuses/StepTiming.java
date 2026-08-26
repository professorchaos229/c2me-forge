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

    public static void dump() {
        if (!ENABLED || NANOS.isEmpty()) return;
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
    }

    private static String format(long nanos) {
        if (nanos >= 1_000_000_000L) return String.format("%.2f s", nanos / 1e9);
        if (nanos >= 1_000_000L) return String.format("%.1f ms", nanos / 1e6);
        if (nanos >= 1_000L) return String.format("%.1f us", nanos / 1e3);
        return nanos + " ns";
    }
}
