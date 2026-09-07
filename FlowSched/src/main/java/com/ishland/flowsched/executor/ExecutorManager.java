package com.ishland.flowsched.executor;

import com.ishland.flowsched.util.Assertions;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

public class ExecutorManager {

    private final BucketTaskPriorityQueue globalWorkQueue;
    private final ConcurrentMap<LockToken, FreeableTaskList> lockListeners = new ConcurrentHashMap<>();
    private final WorkerThread[] workerThreads;

    // Diagnostics. "About twelve chunks generate at once" was inferred from thread-state
    // sampling and never traced to a cause; these separate the candidates. A task that cannot
    // take its locks is put back rather than run, so a deep queue beside idle workers means lock
    // contention, while an empty queue means nothing was eligible and the ceiling is the
    // dependency pyramid rather than anything in the executor.
    private final java.util.concurrent.atomic.AtomicLong locksTaken =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong locksRefused =
            new java.util.concurrent.atomic.AtomicLong();
    /** Nanoseconds tasks spent parked on a lock, and how many such waits ended. */
    private final java.util.concurrent.atomic.AtomicLong parkedNanos =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong parkedWaits =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger running =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Tasks queued but not yet taken by a worker. */
    public int queueSize() {
        return this.globalWorkQueue.size();
    }

    /** Workers inside a task body right now. */
    public int runningTasks() {
        return this.running.get();
    }

    public int workerCount() {
        return this.workerThreads.length;
    }

    /** {@code {locks taken, locks refused}} since start. */
    /** {@code {nanoseconds parked on locks, waits that ended}} since start. */
    public long[] parkedStats() {
        return new long[]{this.parkedNanos.get(), this.parkedWaits.get()};
    }

    public long[] lockStats() {
        return new long[]{this.locksTaken.get(), this.locksRefused.get()};
    }

    void taskBegan() {
        this.running.incrementAndGet();
    }

    void taskEnded() {
        this.running.decrementAndGet();
    }
    public final Semaphore waitObj = new Semaphore(0);

    /**
     * Creates a new executor manager.
     *
     * @param workerThreadCount the number of worker threads.
     */
    public ExecutorManager(int workerThreadCount) {
        this(workerThreadCount, thread -> {});
    }

    /**
     * Creates a new executor manager.
     *
     * @param workerThreadCount the number of worker threads.
     * @param threadInitializer the thread initializer.
     */
    public ExecutorManager(int workerThreadCount, Consumer<Thread> threadInitializer) {
        this(workerThreadCount, threadInitializer, 64);
    }

    /**
     * Creates a new executor manager.
     *
     * @param workerThreadCount the number of worker threads.
     * @param threadInitializer the thread initializer.
     * @param priorityCount the number of priorities.
     */
    public ExecutorManager(int workerThreadCount, Consumer<Thread> threadInitializer, int priorityCount) {
        globalWorkQueue = new BucketTaskPriorityQueue(priorityCount);
        workerThreads = new WorkerThread[workerThreadCount];
        for (int i = 0; i < workerThreadCount; i++) {
            final WorkerThread thread = new WorkerThread(this);
            threadInitializer.accept(thread);
            thread.start();
            workerThreads[i] = thread;
        }
    }

    /**
     * Attempt to lock the given tokens.
     * The caller should discard the task if this method returns false, as it reschedules the task.
     *
     * @return {@code true} if the lock is acquired, {@code false} otherwise.
     */
    boolean tryLock(Task task) {
        retry:
        while (true) {
            LockToken[] lockTokens = task.lockTokens();
            if (lockTokens.length == 0) return true; // fast-path for lock-free cases

            final FreeableTaskList listenerSet = new FreeableTaskList();
            for (int i = 0; i < lockTokens.length; i++) {
                LockToken token = lockTokens[i];
                final FreeableTaskList present = this.lockListeners.putIfAbsent(token, listenerSet);
                if (present != null) {
                    this.locksRefused.incrementAndGet();
                    for (int j = 0; j < i; j++) {
                        this.lockListeners.remove(lockTokens[j], listenerSet);
                    }
                    callListeners(listenerSet); // synchronizes
                    synchronized (present) {
                        if (present.freed) {
                            continue retry;
                        } else {
                            task.parkedAt = System.nanoTime();
                            present.add(task);
                        }
                    }
                    return false;
                }
            }
            this.locksTaken.incrementAndGet();
            return true;
        }
    }

    /**
     * Release the locks held by the given task.
     * @param task the task.
     */
    void releaseLocks(Task task) {
        FreeableTaskList expectedListeners = null;
        for (LockToken token : task.lockTokens()) {
            final FreeableTaskList listeners = this.lockListeners.remove(token);
            if (listeners != null) {
                if (expectedListeners == null) {
                    expectedListeners = listeners;
                } else {
                    Assertions.assertTrue(expectedListeners == listeners, "Inconsistent lock listeners");
                }
            } else {
                throw new IllegalStateException("Lock token " + token + " is not locked");
            }
        }
        if (expectedListeners != null) {
            callListeners(expectedListeners); // synchronizes
        }
    }

    private void callListeners(FreeableTaskList listeners) {
        synchronized (listeners) {
            listeners.freed = true;
            if (listeners.isEmpty()) return;
            long now = 0L;
            for (Task listener : listeners) {
                long parked = listener.parkedAt;
                if (parked != 0L) {
                    if (now == 0L) now = System.nanoTime();
                    this.parkedNanos.addAndGet(now - parked);
                    this.parkedWaits.incrementAndGet();
                    listener.parkedAt = 0L;
                }
                listener.reset();
                this.reschedule0(listener, listener.pendingPriority);
            }
        }
    }

    Task doDequeue() {
        return this.globalWorkQueue.dequeue();
    }

    /**
     * Shuts down the executor manager.
     */
    public void shutdown() {
        for (WorkerThread workerThread : workerThreads) {
            workerThread.shutdown();
        }
        this.waitObj.release(workerThreads.length * 128);
    }

    /**
     * Schedules a task.
     * @param task the task.
     */
    public void schedule(Task task, int priority) {
        reschedule0(task, priority);
    }

    private void reschedule0(Task task, int priority) {
        task.pendingPriority = priority;
        if (this.globalWorkQueue.requeue(task, priority)) {
            this.waitObj.release(1);
        }
    }

    /**
     * Schedules a runnable for execution with the given priority.
     *
     * @param runnable the runnable.
     * @param priority the priority.
     */
    public void schedule(Runnable runnable, int priority) {
        this.schedule(new SimpleTask(runnable), priority);
    }

    /**
     * Creates an executor that schedules runnables with the given priority.
     *
     * @param priority the priority.
     * @return the executor.
     */
    public Executor executor(int priority) {
        return runnable -> this.schedule(runnable, priority);
    }

    /**
     * Notifies the executor manager that the priority of the given task has changed.
     *
     * @param task the task.
     */
    public void changePriority(Task task, int priority) {
        this.reschedule0(task, priority);
    }

    private static class FreeableTaskList extends ReferenceArrayList<Task> {

        private boolean freed = false;

    }

}
