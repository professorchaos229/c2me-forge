package com.ishland.c2me.server.utils.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two things that can actually go wrong here: the bit arithmetic at negative coordinates, and
 * the file round-trip. Both are silent failures -- a wrong bit skips a chunk that was never
 * generated, which pits the world with holes that no later pregeneration repairs.
 */
class GeneratedChunkIndexTest {

    @TempDir
    Path dir;

    private GeneratedChunkIndex index() {
        return new GeneratedChunkIndex(this.dir.resolve("c2me_generated_chunks.bin"));
    }

    @Test
    void emptyIndexClaimsNothing() {
        final GeneratedChunkIndex index = index();
        assertFalse(index.isGenerated(0, 0));
        assertFalse(index.isGenerated(-1, -1));
        assertFalse(index.isGenerated(1_000_000, -1_000_000));
        assertEquals(0, index.markedChunks());
    }

    @Test
    void marksOnlyTheChunkAsked() {
        final GeneratedChunkIndex index = index();
        index.mark(5, 7);
        assertTrue(index.isGenerated(5, 7));
        //Same region, every neighbour: a broken bit index shows up as one of these coming back set.
        assertFalse(index.isGenerated(6, 7));
        assertFalse(index.isGenerated(4, 7));
        assertFalse(index.isGenerated(5, 8));
        assertFalse(index.isGenerated(5, 6));
        //x and z transposed must not collide.
        assertFalse(index.isGenerated(7, 5));
        assertEquals(1, index.markedChunks());
    }

    /**
     * Negative coordinates are where a bit index goes wrong. Chunk -1 lives in region -1 at
     * offset 31, and {@code -1 >> 5} is -1 while {@code -1 & 31} is 31 -- get either wrong and
     * the whole negative quadrant aliases onto the positive one.
     */
    @Test
    void negativeCoordinatesDoNotAlias() {
        final GeneratedChunkIndex index = index();
        final int[][] points = {
                {0, 0}, {-1, -1}, {-32, -32}, {-33, -33}, {31, 31}, {32, 32},
                {-1, 0}, {0, -1}, {-32, 31}, {31, -32}, {-1000, 2000}, {2000, -1000},
        };
        for (int[] p : points) {
            index.mark(p[0], p[1]);
        }
        for (int[] p : points) {
            assertTrue(index.isGenerated(p[0], p[1]),
                    "lost mark at " + p[0] + "," + p[1]);
        }
        assertEquals(points.length, index.markedChunks(),
                "two distinct chunks collided onto one bit");
        //The mirror of each point must stay clear unless it was marked in its own right.
        assertFalse(index.isGenerated(1, 1));
        assertFalse(index.isGenerated(-2, -2));
        assertFalse(index.isGenerated(1000, -2000));
    }

    @Test
    void markIsIdempotent() {
        final GeneratedChunkIndex index = index();
        index.mark(3, 4);
        index.mark(3, 4);
        index.mark(3, 4);
        assertEquals(1, index.markedChunks());
    }

    @Test
    void survivesSaveAndReload() {
        final GeneratedChunkIndex written = index();
        for (int x = -70; x <= 70; x += 7) {
            for (int z = -70; z <= 70; z += 11) {
                written.mark(x, z);
            }
        }
        final long expected = written.markedChunks();
        written.save();

        final GeneratedChunkIndex read = index();
        read.load();
        assertEquals(expected, read.markedChunks());
        for (int x = -70; x <= 70; x += 7) {
            for (int z = -70; z <= 70; z += 11) {
                assertTrue(read.isGenerated(x, z), "lost " + x + "," + z + " across a save");
            }
        }
        //And nothing extra came back.
        assertFalse(read.isGenerated(-69, -69));
        assertFalse(read.isGenerated(1, 1));
    }

    @Test
    void truncatedFileYieldsAnEmptyIndexRatherThanFalseMarks() throws IOException {
        final GeneratedChunkIndex written = index();
        for (int i = 0; i < 500; i++) {
            written.mark(i, i);
        }
        written.save();

        final Path file = this.dir.resolve("c2me_generated_chunks.bin");
        final byte[] full = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(full, full.length / 3));

        final GeneratedChunkIndex read = index();
        read.load();
        //Dropping everything is the correct answer: re-generating is cheap, a false mark is not.
        assertEquals(0, read.markedChunks());
        assertFalse(read.isGenerated(1, 1));
        assertFalse(read.isGenerated(100, 100));
    }

    @Test
    void foreignFileIsIgnored() throws IOException {
        final Path file = this.dir.resolve("c2me_generated_chunks.bin");
        Files.write(file, "this is not a chunk index, it is a text file".getBytes());
        final GeneratedChunkIndex read = index();
        read.load();
        assertEquals(0, read.markedChunks());
        assertFalse(read.isGenerated(0, 0));
    }

    @Test
    void missingFileIsNotAnError() {
        final GeneratedChunkIndex read = index();
        read.load();
        assertEquals(0, read.markedChunks());
    }

    /**
     * Marking runs on the chunk-completion threads, so concurrent marks into one region are the
     * normal case. Losing one is tolerated by design; losing the region, or seeing a bit that was
     * never set, is not.
     */
    @Test
    void concurrentMarksDoNotInventBits() throws Exception {
        final GeneratedChunkIndex index = index();
        final int threads = 8;
        final int perThread = 1000;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            for (int t = 0; t < threads; t++) {
                final int offset = t;
                pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        index.mark(offset, i);
                    }
                    return null;
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < perThread; i++) {
                assertTrue(index.isGenerated(t, i), "lost mark at " + t + "," + i);
            }
        }
        //Nothing outside the marked set may have appeared.
        assertFalse(index.isGenerated(threads, 0));
        assertFalse(index.isGenerated(0, perThread));
        assertEquals((long) threads * perThread, index.markedChunks());
    }

    /**
     * Saving happens on a timer while chunks are still completing, so the writer always races the
     * markers. The file records its own region count in the header, so a region appearing between
     * counting and writing would make that count a lie and the next load would hit EOF and throw
     * the whole index away.
     */
    @Test
    void savingWhileMarkingProducesALoadableFile() throws Exception {
        final GeneratedChunkIndex index = index();
        final int chunks = 20_000;
        final CountDownLatch done = new CountDownLatch(1);
        final Thread marker = new Thread(() -> {
            //Spread wide so new regions keep appearing underneath the saves.
            for (int i = 0; i < chunks; i++) {
                index.mark(i * 17, i * 31);
            }
            done.countDown();
        });
        marker.start();
        while (!done.await(2, TimeUnit.MILLISECONDS)) {
            index.save();
        }
        marker.join();
        index.save();

        final GeneratedChunkIndex read = index();
        read.load();
        assertEquals(chunks, read.markedChunks(),
                "the final save did not round-trip every mark");
        for (int i = 0; i < chunks; i++) {
            assertTrue(read.isGenerated(i * 17, i * 31), "lost mark " + i);
        }
    }

    @Test
    void clearRemovesEverything() {
        final GeneratedChunkIndex index = index();
        index.mark(1, 2);
        index.mark(-5, -6);
        index.save();
        index.clear();
        assertEquals(0, index.markedChunks());
        assertFalse(index.isGenerated(1, 2));

        final GeneratedChunkIndex read = index();
        read.load();
        assertEquals(0, read.markedChunks());
    }
}
