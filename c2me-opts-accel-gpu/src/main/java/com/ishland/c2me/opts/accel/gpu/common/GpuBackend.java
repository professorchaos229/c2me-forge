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

import com.ishland.c2me.opts.accel.gpu.gen.CLKernelGen;
import com.ishland.c2me.opts.accel.gpu.runtime.BatchCoalescer;
import com.ishland.c2me.opts.accel.gpu.runtime.CLDensityProgram;
import com.ishland.c2me.opts.accel.gpu.runtime.CLDevices;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Device selection and the compiled-program cache, one of each per game.
 *
 * <p>Compiling a kernel takes long enough that doing it per chunk would be worse than not doing
 * it at all, and the same handful of density graphs are used for every chunk in a dimension. So
 * programs are keyed by the graph and built once.
 *
 * <p>Every way of not using the GPU logs a reason. There is no configuration in which this
 * quietly does nothing: an absent device, a graph with an unsupported node, a device that starts
 * failing -- each says so once, with enough detail to act on. A silent fallback is the one
 * outcome that would look exactly like acceleration that simply is not helping.
 */
public final class GpuBackend {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * Positions one program can evaluate per dispatch.
     *
     * <p>Well above the coalescer's target so a batch is sealed by the timer rather than by
     * running out of room, and small enough that the recycled host buffers stay a few megabytes.
     */
    private static final int MAX_BATCH = Integer.getInteger("c2me.gpu.maxBatch", 1 << 17);

    private static volatile boolean initialised;
    private static volatile CLDevices.DeviceInfo device;

    /**
     * Compiled programs by graph.
     *
     * <p>Keyed on the AST rather than on the density-function object because the object is
     * rebuilt for every chunk while the graph is not. The DFC gives its noise samplers value
     * equality precisely so that keys like this one work, and the seed is part of that -- two
     * dimensions with different seeds produce unequal graphs and get separate programs.
     *
     * <p>Null values are remembered too: a graph that could not be compiled must not be tried
     * again on the next chunk, and the reason is logged only the first time.
     */
    private static final Map<Object, CoalescedProgram> PROGRAMS = new ConcurrentHashMap<>();

    /** Marker for a graph known not to compile. ConcurrentHashMap will not hold a null value. */
    private static final CoalescedProgram UNCOMPILABLE =
            new CoalescedProgram(null, null);

    private static final AtomicLong gpuFills = new AtomicLong();
    private static final AtomicLong cpuFills = new AtomicLong();

    private GpuBackend() {
    }

    /** A program together with the dispatcher that feeds it. */
    public record CoalescedProgram(CLDensityProgram program, BatchCoalescer coalescer) {
        public boolean usable() {
            return this.coalescer != null;
        }
    }

    /**
     * The chosen device, or null if there is none.
     *
     * <p>Selection is attempted once. If it fails there is nothing to retry: the set of OpenCL
     * devices does not change while the game runs.
     */
    public static CLDevices.DeviceInfo device() {
        if (!initialised) {
            synchronized (GpuBackend.class) {
                if (!initialised) {
                    try {
                        device = CLDevices.select();
                        if (device == null) {
                            LOGGER.info("No usable OpenCL device; density functions stay on the CPU");
                        }
                    } catch (Throwable t) {
                        LOGGER.warn("OpenCL unavailable; density functions stay on the CPU", t);
                        device = null;
                    }
                    initialised = true;
                }
            }
        }
        return device;
    }

    /** Graphs a compile has been started for, so it is started exactly once. */
    private static final Set<Object> COMPILING = ConcurrentHashMap.newKeySet();

    /**
     * Where kernels are built.
     *
     * <p>One thread, and off the worldgen pool, both for the same measured reason. Compiling was
     * originally done inline on whichever worldgen thread first needed the kernel, without a lock
     * so that racing threads would not queue behind each other. At world load that is exactly
     * backwards: eleven threads reach the same graph within milliseconds, all hand the driver the
     * same megabyte of source at once, and a kernel that takes 739 ms on its own took 10,273 ms.
     * The spawn area sat at 0% for thirteen seconds while every worker blocked on it.
     *
     * <p>Serialising the compiles removes the contention, and moving them off the pool removes
     * the stall: chunks needing a kernel that is not ready yet generate on the CPU and pick it up
     * once it lands. Nothing waits for a compiler.
     */
    private static final java.util.concurrent.ExecutorService COMPILER =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                // Normal priority, not minimum: nothing waits on this thread any more, but
                // every chunk generated before it finishes is one the device did not accelerate,
                // so starving it behind eleven busy worldgen threads is its own kind of cost.
                Thread thread = new Thread(runnable, "C2ME GPU kernel compiler");
                thread.setDaemon(true);
                return thread;
            });

    /**
     * The program for {@code graph} if it is ready.
     *
     * @return null when this graph is not running on the GPU right now -- it may be uncompilable,
     *         or the kernel may simply still be building. Either way the caller uses the CPU.
     */
    public static CoalescedProgram programFor(AstNode graph, String what) {
        return programFor(graph, java.util.List.of(graph), what);
    }

    /**
     * One program evaluating all of {@code graphs} in a single dispatch.
     *
     * <p>The graphs of one dimension's interpolators share both their positions -- every
     * interpolator samples the same corner lattice -- and most of their structure, so one
     * program for all of them turns a chunk's nine-ish launches into one, and the shared
     * outlining plan emits their common sub-graphs once.
     *
     * <p>Keyed by the identity of the graph list's elements: {@code graphOf} caches the
     * optimised graph per recorded graph, so the same dimension presents the same objects
     * every chunk, and comparing them by identity avoids a deep graph comparison per lookup.
     */
    public static CoalescedProgram programFor(List<AstNode> graphs, String what) {
        return programFor(new MergedKey(graphs), graphs, what);
    }

    private static CoalescedProgram programFor(Object key, List<AstNode> graphs, String what) {
        CoalescedProgram existing = PROGRAMS.get(key);
        if (existing != null) return existing.usable() ? existing : null;

        CLDevices.DeviceInfo dev = device();
        if (dev == null) return null;

        if (COMPILING.add(key)) {
            COMPILER.execute(() -> {
                try {
                    PROGRAMS.put(key, build(dev, graphs, what));
                } catch (Throwable t) {
                    LOGGER.warn("{} could not be built; staying on the CPU", what, t);
                    PROGRAMS.put(key, UNCOMPILABLE);
                } finally {
                    COMPILING.remove(key);
                }
            });
        }
        return null;
    }

    /** Identity over the element list; see {@link #programFor(List, String)}. */
    private static final class MergedKey {
        private final List<AstNode> graphs;
        private final int hash;

        MergedKey(List<AstNode> graphs) {
            this.graphs = List.copyOf(graphs);
            int h = this.graphs.size();
            for (AstNode graph : this.graphs) h = h * 31 + System.identityHashCode(graph);
            this.hash = h;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof MergedKey other) || other.graphs.size() != this.graphs.size()) {
                return false;
            }
            for (int i = 0; i < this.graphs.size(); i++) {
                if (this.graphs.get(i) != other.graphs.get(i)) return false;
            }
            return true;
        }

        @Override
        public int hashCode() {
            return this.hash;
        }
    }

    /**
     * Reasons already reported.
     *
     * <p>The program cache keys on the graph, and a graph holding per-chunk objects is a
     * different key every chunk, so without this the same sentence is logged thousands of times
     * a second. Keyed by the reason rather than the graph: one line per distinct cause is what
     * anyone reading the log needs, and it is the same line every time regardless.
     */
    private static final Set<String> reported = ConcurrentHashMap.newKeySet();

    private static CoalescedProgram build(CLDevices.DeviceInfo dev, List<AstNode> graphs, String what) {
        for (AstNode graph : graphs) {
            Set<String> unsupported = CLKernelGen.unsupportedTypes(graph);
            if (!unsupported.isEmpty()) {
                if (reported.add(what + unsupported)) {
                    LOGGER.info("{} stays on the CPU; no OpenCL emitter for: {}", what, unsupported);
                }
                return UNCOMPILABLE;
            }
        }
        long began = System.nanoTime();
        CLDensityProgram program = CLDensityProgram.compile(dev, graphs, MAX_BATCH);
        if (program == null) {
            LOGGER.info("{} stays on the CPU; the kernel could not be built", what);
            return UNCOMPILABLE;
        }
        LOGGER.info("{} compiled for the GPU in {} ms", what, (System.nanoTime() - began) / 1_000_000);
        return new CoalescedProgram(program, new BatchCoalescer(program));
    }

    /** How often the running total is printed. Rare enough not to be noise, often enough to see. */
    private static final int REPORT_EVERY = Integer.getInteger("c2me.gpu.reportEvery", 512);

    public static void countGpuFill() {
        long n = gpuFills.incrementAndGet();
        if (n % REPORT_EVERY == 0) {
            LOGGER.info("{}", describe());
            if (GpuVerification.ENABLED) LOGGER.info("{}", GpuVerification.describe());
            LOGGER.info("{}", GpuFill.describe());
            if (com.ishland.c2me.opts.accel.gpu.runtime.PipelineProfile.ENABLED) {
                LOGGER.info("{}", com.ishland.c2me.opts.accel.gpu.runtime.PipelineProfile.describe());
            }
        }
    }

    public static void countCpuFill() {
        cpuFills.incrementAndGet();
    }

    /**
     * A line for the log describing how much of the work actually reached the device.
     *
     * <p>Worth printing periodically rather than only on request: "installed and helping" and
     * "installed and idle" are otherwise indistinguishable from inside the game.
     */
    public static String describe() {
        long gpu = gpuFills.get();
        long cpu = cpuFills.get();
        if (gpu + cpu == 0) return "no density grids filled yet";
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%d grids on GPU, %d on CPU (%.1f%%)",
                gpu, cpu, 100.0 * gpu / (gpu + cpu)));
        for (Map.Entry<Object, CoalescedProgram> entry : PROGRAMS.entrySet()) {
            if (entry.getValue().usable()) {
                sb.append("; ").append(entry.getValue().coalescer().describeStats());
            }
        }
        return sb.toString();
    }

    /**
     * Forgets a compiled program.
     *
     * <p>Only for a dimension going away. The graph key holds the noise samplers, so keeping it
     * would keep an unloaded world's state alive along with its device buffers.
     */
    public static void release(AstNode graph) {
        CoalescedProgram removed = PROGRAMS.remove(graph);
        if (removed != null && removed.usable()) {
            removed.coalescer().close();
        }
    }

    /** Present so the class is loaded, and the device probed, before any chunk needs it. */
    public static void warmUp(DensityFunction ignored) {
        device();
    }
}
