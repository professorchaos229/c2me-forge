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

package com.ishland.c2me.opts.accel.gpu.runtime;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Merges the density requests of many worldgen threads into single GPU dispatches.
 *
 * <p>This exists because of a measurement, not a preference. A dispatch costs about 210 us of
 * fixed overhead on gfx1100 regardless of size, and throughput only saturates around a quarter
 * of a million positions. One chunk's noise grid is roughly 1,200 cell corners, so a chunk
 * dispatched on its own runs at a few percent of what the card can do -- the launch is nearly
 * all of the cost and the compute nearly none of it. Sixteen to sixty-four chunks in one
 * dispatch is where it becomes worth doing at all.
 *
 * <p>Upstream reaches that batch size by hanging generation off a region-level chunk status,
 * which needs the chunk-system rewrite underneath it. This gets there a different way: worldgen
 * is already massively parallel, so at any instant a dozen or more threads are each about to ask
 * for their own chunk's grid. Collecting those into one launch needs no changes to the chunk
 * pipeline at all.
 *
 * <h2>How it works</h2>
 *
 * <p>Group commit. The first thread to arrive opens a batch and becomes its leader; later
 * arrivals append their positions to the same buffers and wait. The leader waits a short while
 * for company, seals the batch, runs one kernel for all of it, scatters the results back into
 * each caller's array and wakes them.
 *
 * <p>The leader's wait extends for as long as another dispatch is still in flight, because
 * waiting is free then -- the device is busy, and the batch grows for nothing. In steady state
 * that makes the batch size settle at "everything that arrived during the previous dispatch",
 * which is the behaviour one would hand-tune towards anyway.
 *
 * <p>{@link #submit} returns false rather than throwing when the GPU should not be used: the
 * batch stayed too small to be worth a launch, the device failed, or the request is larger than
 * the program's capacity. The caller evaluates on the CPU in that case, which is not an error
 * path but the other half of a working system.
 */
public final class BatchCoalescer implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * Positions that seal a batch immediately.
     *
     * <p>A ceiling, not a goal. With a bounded number of worldgen threads the batch is normally
     * sealed by the timer long before this; the trigger matters when a few very large requests
     * arrive together and would otherwise overflow the buffers.
     */
    public static final int TARGET_BATCH = Integer.getInteger("c2me.gpu.targetBatch", 65536);

    /**
     * Below this a sealed batch is handed back to the CPU. Zero: never.
     *
     * <p>It was 8192, and that was measured to be a mistake. Declining costs the caller the wait
     * it just spent and then makes it do the work anyway, so the threshold only pays if the wait
     * were free. Worse, a single threshold cannot be right for every kernel: one chunk's grid is
     * about 1,225 positions, which at the ~210 us dispatch floor is ~5.8 M pos/s -- nineteen
     * times the 0.3 M pos/s the terrain function manages on a CPU thread, and roughly break-even
     * against the 2-5 M pos/s of the cheap ones. Whether a kernel is worth using at all is a
     * per-kernel question, and {@code SlowKernelGuard} is the thing that answers it from
     * measurement. This threshold was answering it by guess, for all of them at once.
     */
    public static final int MIN_DISPATCH = Integer.getInteger("c2me.gpu.minDispatch", 0);

    /**
     * Longest a leader waits for other threads to join, in microseconds. Zero: it does not.
     *
     * <p>Speculative waiting was the single largest cost this module added. Roughly three
     * quarters of batches were declined after lingering, so the common path was: block the
     * worldgen thread up to 1.5 ms, give up, compute on the CPU regardless. Across a world load
     * that outweighed everything the kernels saved -- spawn generation took 21 s with the device
     * and 12 s without.
     *
     * <p>Batching still happens, but only when it is free: a leader that finds a dispatch already
     * in flight waits for it, because its own launch would have queued behind that one anyway,
     * and the batch grows while it waits. What is gone is waiting for callers who may never come.
     *
     * <p>The default became non-zero when submission went asynchronous. The measurement above
     * was taken when the lingering thread WAS the worldgen thread, blocked for the whole wait;
     * with {@link #submitAsync} the leader is a helper thread, the worker has returned to submit
     * its remaining grids, and it must wait for all of them to finish regardless -- so the linger
     * overlaps work instead of displacing it. The adaptive halving below still strips the wait
     * away when nobody ever joins.
     */
    public static final long LINGER_MAX_US = Long.getLong("c2me.gpu.lingerMicros", 300L);

    /**
     * Shortest that wait may adapt down to.
     *
     * <p>The wait is halved every time it fails to gather anyone, so a single-threaded caller --
     * one player walking into new terrain, no pregeneration running -- stops paying for company
     * that is not coming. It is not driven to zero: worldgen alternates between parallel and
     * serial phases, and a floor keeps a little coalescing available when it turns parallel
     * again, without needing a separate probe to discover that.
     */
    public static final long LINGER_MIN_US = Long.getLong("c2me.gpu.lingerMinMicros", 0L);

    private final CLDensityProgram program;
    private final int capacity;

    /** Mirrors the program's stream count; see the gather loop. */
    private static final int STREAM_LIMIT = CLDensityProgram.STREAMS;

    private final ReentrantLock lock = new ReentrantLock();

    /** Signalled on every state change: a member joining, a seal, a dispatch completing. */
    private final Condition changed = this.lock.newCondition();

    /** The batch currently accepting members, or null if none is open. */
    private Batch open;

    /**
     * How many leaders are dispatching right now.
     *
     * <p>This used to be a boolean, because the program had one command queue and one set of
     * buffers -- a second dispatch could only queue behind the first. The program now owns a
     * pool of independent streams, so up to that many dispatches genuinely run side by side on
     * the device, and this is a count rather than a gate. Leaders block only once every stream
     * is busy, which CLDensityProgram.evaluate handles by borrowing.
     */
    private int dispatching;

    /**
     * Leaders that have not yet published their batch.
     *
     * <p>Only {@link #close()} reads it, and only so that it can wait for every batch to be
     * resolved before freeing device memory some kernel may still be reading.
     */
    private int activeLeaders;

    /** Current leader wait, adapted between the two bounds above. Guarded by {@link #lock}. */
    private long lingerNanos = LINGER_MAX_US * 1000L;

    /** Recycled buffers; allocating megabytes per dispatch would give back what batching wins. */
    private final Deque<Buffers> pool = new ArrayDeque<>();

    private final AtomicLong dispatches = new AtomicLong();
    private final AtomicLong dispatchedPositions = new AtomicLong();
    private final AtomicLong dispatchedMembers = new AtomicLong();
    private final AtomicLong declined = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    /**
     * Wall time inside the dispatch, summed.
     *
     * <p>Covers the staging copies, the transfers and the blocking read as well as the kernel,
     * because that whole span is what a caller waits for and what the CPU alternative has to be
     * compared against. A kernel-only figure would flatter the device.
     */
    private final AtomicLong dispatchNanos = new AtomicLong();

    private boolean closed;

    /** Graphs the program evaluates per position; scales result storage and copies. */
    private final int graphs;

    public BatchCoalescer(CLDensityProgram program) {
        this.program = program;
        this.capacity = program.maxBatch();
        this.graphs = program.graphs();
    }

    /** Position and result storage for one in-flight batch. */
    private static final class Buffers {
        final int[] xs;
        final int[] ys;
        final int[] zs;
        final double[] out;

        Buffers(int capacity, int graphs) {
            this.xs = new int[capacity];
            this.ys = new int[capacity];
            this.zs = new int[capacity];
            this.out = new double[capacity * graphs];
        }
    }

    /** One caller's slice of a batch: where its positions landed, and where results go. */
    private record Member(double[] target, int offset, int count) {
    }

    private static final class Batch {
        Buffers buffers;
        int count;
        final List<Member> members = new ObjectArrayList<>();

        /** Set when the batch must stop accepting members: full, or the leader's wait expired. */
        boolean sealed;

        /** Set while the batch has no leader arranged; the next claimant takes the role. */
        boolean leaderPending;

        /** Set once results are in each member's array, or once the batch is given up on. */
        boolean done;

        /** True when members must fall back to the CPU: too small, or the device failed. */
        boolean rejected;
    }

    /**
     * Evaluates {@code count} positions into {@code out}, batched with whatever else is pending.
     *
     * @return true if {@code out} now holds GPU results; false if the caller must compute them
     *         itself. False is an ordinary outcome, not a failure.
     */
    public boolean submit(int[] xs, int[] ys, int[] zs, double[] out, int count) {
        this.lock.lock();
        try {
            Batch batch = join(xs, ys, zs, out, count);
            if (batch == null) return false;
            return batch.leaderPending ? leadFrom(batch) : awaitDone(batch);
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * A submitted request whose result has not been waited for yet. Opaque outside this class;
     * hand it back to {@link #await}.
     */
    public static final class Pending {
        private final Batch batch;

        private Pending(Batch batch) {
            this.batch = batch;
        }
    }

    /**
     * As {@link #submit}, but returns immediately; {@link #await} collects the answer.
     *
     * <p>What this buys is not the caller's own latency -- it must wait before reading the
     * array either way -- but everyone else's batch. A chunk has around nine interpolator
     * grids, and submitted one blocking call at a time they parade through nine coalescers in
     * single file, each seeing one caller at a time. Submitted together, every worker has nine
     * requests standing in nine queues at once, the workers' requests for the same kernel
     * overlap, and the coalescer can finally merge across chunks -- which is where the batch
     * sizes the device needs actually come from.
     *
     * <p>When this request opens a new batch, the batch needs a leader to gather company and
     * dispatch, and this caller has declined the job by not blocking -- so it is handed to
     * {@link #LEADERS}. A request that joins an existing batch needs no thread at all.
     *
     * @return a handle for {@link #await}, or null if the request cannot go to the GPU and the
     *         caller should compute it directly
     */
    public Pending submitAsync(int[] xs, int[] ys, int[] zs, double[] out, int count) {
        this.lock.lock();
        try {
            Batch batch = join(xs, ys, zs, out, count);
            if (batch == null) return null;
            if (batch.leaderPending) {
                batch.leaderPending = false;
                LEADERS.execute(() -> {
                    this.lock.lock();
                    try {
                        lead(batch);
                    } finally {
                        this.lock.unlock();
                    }
                });
            }
            return new Pending(batch);
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Waits for a {@link #submitAsync} request.
     *
     * @return true if the target array now holds GPU results; false means compute them on the
     *         CPU, exactly as a false return from {@link #submit} does
     */
    public boolean await(Pending pending) {
        this.lock.lock();
        try {
            return awaitDone(pending.batch);
        } finally {
            this.lock.unlock();
        }
    }

    /** Threads that lead batches nobody is willing to block for. Shared by every coalescer. */
    private static final java.util.concurrent.ExecutorService LEADERS =
            java.util.concurrent.Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "c2me-gpu-batch-leader");
                thread.setDaemon(true);
                return thread;
            });

    /**
     * Joins the open batch, opening one if needed. Called and returns with the lock held.
     *
     * @return the joined batch, with {@code leaderPending} set if this request opened it and a
     *         leader still has to be arranged; null if the request cannot be taken at all
     */
    private Batch join(int[] xs, int[] ys, int[] zs, double[] out, int count) {
        if (count <= 0 || count > this.capacity) return null;
        if (this.closed) return null;

        // A request that would overflow the open batch cannot be split across two of them:
        // each member needs its results contiguous. Seal the open batch and start a fresh
        // one instead.
        if (this.open != null && this.open.count + count > this.capacity) {
            this.open.sealed = true;
            this.changed.signalAll();
            this.open = null;
        }

        boolean leader = this.open == null;
        if (leader) {
            Batch fresh = new Batch();
            fresh.buffers = this.pool.pollLast();
            if (fresh.buffers == null) fresh.buffers = new Buffers(this.capacity, this.graphs);
            fresh.leaderPending = true;
            this.open = fresh;
            this.activeLeaders++;
        }
        Batch batch = this.open;

        int offset = batch.count;
        System.arraycopy(xs, 0, batch.buffers.xs, offset, count);
        System.arraycopy(ys, 0, batch.buffers.ys, offset, count);
        System.arraycopy(zs, 0, batch.buffers.zs, offset, count);
        batch.count = offset + count;
        batch.members.add(new Member(out, offset, count));

        if (batch.count >= TARGET_BATCH) batch.sealed = true;
        this.changed.signalAll();
        return batch;
    }

    /** The synchronous caller's leadership: claims the pending role and leads in place. */
    private boolean leadFrom(Batch batch) {
        batch.leaderPending = false;
        return lead(batch);
    }

    /** Waits for company, then dispatches for everyone. Called with the lock held, returns with it. */
    private boolean lead(Batch batch) {
        int members = gather(batch);

        if (this.open == batch) this.open = null;
        batch.sealed = true;

        if (this.closed) {
            return finish(batch, true);
        }
        if (batch.count < MIN_DISPATCH) {
            // Not worth a launch; everyone goes to the CPU. Whether to keep waiting as long
            // next time is a separate question from whether this batch was big enough, and
            // answering it with "no" was a mistake worth spelling out: a batch that gathered
            // several callers and still came up short is a thin workload, not a serial one, and
            // shortening the wait can only make the next batch smaller still. The wait is cut
            // only when it gathered nobody at all.
            this.declined.incrementAndGet();
            adaptLinger(members > 1);
            return finish(batch, true);
        }
        adaptLinger(members > 1);

        // No wait here any more. Borrowing a stream inside evaluate() is what limits how many
        // dispatches are in flight, and blocking here instead would recreate the serialisation
        // this pool exists to remove.
        this.dispatching++;

        boolean ok;
        this.lock.unlock();
        long began = System.nanoTime();
        try {
            this.program.evaluate(batch.buffers.xs, batch.buffers.ys, batch.buffers.zs,
                    batch.buffers.out, batch.count);
            this.dispatchNanos.addAndGet(System.nanoTime() - began);
            ok = true;
        } catch (Throwable t) {
            // A device that starts failing mid-session must not take worldgen down with it.
            // Everyone in this batch falls back; the log is what keeps that visible.
            if (this.failures.getAndIncrement() == 0) {
                LOGGER.warn("GPU dispatch failed; this batch and any others fall back to CPU", t);
            }
            ok = false;
        } finally {
            this.lock.lock();
            this.dispatching--;
        }

        if (ok) {
            // The kernel's output is graph-major over the WHOLE batch, so one member's results
            // are not contiguous: graph g's block starts at g * batchCount. Each member gets a
            // per-graph slice copied into its own graph-major layout over its own count.
            int batchCount = batch.count;
            for (Member member : batch.members) {
                for (int g = 0; g < this.graphs; g++) {
                    System.arraycopy(batch.buffers.out, g * batchCount + member.offset(),
                            member.target(), g * member.count(), member.count());
                }
            }
            this.dispatches.incrementAndGet();
            this.dispatchedPositions.addAndGet((long) batch.count * this.graphs);
            this.dispatchedMembers.addAndGet(batch.members.size());
        }
        return finish(batch, !ok);
    }

    /**
     * The leader's wait for other threads.
     *
     * @return how many members the batch had when the wait ended
     */
    private int gather(Batch batch) {
        long deadline = System.nanoTime() + this.lingerNanos;
        while (!batch.sealed && !this.closed) {
            if (this.dispatching >= STREAM_LIMIT) {
                // Every stream is busy, so sealing now would only block on the borrow. Waiting
                // costs nothing and the batch grows meanwhile; recheck when one frees up.
                this.changed.awaitUninterruptibly();
                continue;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                this.changed.awaitNanos(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return batch.members.size();
    }

    /** Publishes the outcome to the waiting members and recycles the buffers. Lock held. */
    private boolean finish(Batch batch, boolean rejected) {
        this.pool.addLast(batch.buffers);
        batch.buffers = null;
        batch.rejected = rejected;
        batch.done = true;
        this.activeLeaders--;
        this.changed.signalAll();
        return !rejected;
    }

    private boolean awaitDone(Batch batch) {
        while (!batch.done) {
            this.changed.awaitUninterruptibly();
        }
        return !batch.rejected;
    }

    private void adaptLinger(boolean coalesced) {
        long max = LINGER_MAX_US * 1000L;
        long min = LINGER_MIN_US * 1000L;
        this.lingerNanos = coalesced ? max : Math.max(min, this.lingerNanos / 2);
    }

    /**
     * Dispatch count, total positions, total members, declined batches, failed dispatches, and
     * nanoseconds spent dispatching.
     */
    public long[] stats() {
        return new long[]{this.dispatches.get(), this.dispatchedPositions.get(),
                this.dispatchedMembers.get(), this.declined.get(), this.failures.get(),
                this.dispatchNanos.get()};
    }

    public String describeStats() {
        long[] s = stats();
        if (s[0] == 0) {
            return String.format("no dispatches (%d declined, %d failed)", s[3], s[4]);
        }
        double seconds = this.dispatchNanos.get() / 1e9;
        return String.format("%d dispatches, %.0f positions and %.1f callers each, "
                        + "%.0f us each, %.1f M pos/s, %d declined, %d failed",
                s[0], s[1] / (double) s[0], s[2] / (double) s[0],
                this.dispatchNanos.get() / (double) s[0] / 1000.0,
                seconds > 0 ? s[1] / seconds / 1e6 : 0.0, s[3], s[4]);
    }

    /**
     * Stops accepting work and releases the program.
     *
     * <p>Waits for every batch still in flight rather than pulling the program out from under
     * one: freeing device buffers while a kernel is reading them is a crash, not an error code.
     * Batches that had not dispatched yet are released to the CPU, so no caller is left waiting
     * on a device that is going away.
     */
    @Override
    public void close() {
        this.lock.lock();
        try {
            this.closed = true;
            if (this.open != null) this.open.sealed = true;
            this.changed.signalAll();
            while (this.activeLeaders > 0) {
                this.changed.awaitUninterruptibly();
            }
            this.program.close();
        } finally {
            this.lock.unlock();
        }
    }
}
