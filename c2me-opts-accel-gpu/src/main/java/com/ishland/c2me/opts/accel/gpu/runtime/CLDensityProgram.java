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

import com.ishland.c2me.opts.accel.gpu.gen.CLBlendedTable;
import com.ishland.c2me.opts.accel.gpu.gen.CLGenContext;
import com.ishland.c2me.opts.accel.gpu.gen.CLKernelGen;
import com.ishland.c2me.opts.accel.gpu.gen.CLNoiseTable;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import org.lwjgl.opencl.CL10;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One density-function graph compiled to a device program, with its buffers resident.
 *
 * <p>Compilation and upload happen once per graph. Noise state is uploaded here rather than
 * baked into the source, so the source depends only on the shape of the graph -- which is what
 * makes the compiled program reusable across worlds and cacheable.
 *
 * <p>Position buffers are allocated once at {@code maxBatch} and rewritten per dispatch.
 * Reallocating device memory per call would cost more than the kernel saves.
 *
 * <p>Thread-safe, and deliberately so. The program owns a pool of independent streams -- each a
 * command queue, its own position and output buffers, and its own kernel object -- and
 * {@link #evaluate} borrows one for the duration of a dispatch. Anything less than all three is
 * not independent: kernel arguments are bound per kernel object, and two dispatches sharing
 * position buffers would overwrite each other's inputs.
 *
 * <p>This replaces a single shared queue on which every dispatch ended with clFinish. clFinish
 * waits for the whole queue rather than for one dispatch, so twelve worker threads took turns on
 * the device, each paying the fixed per-dispatch cost in series. The read-only noise tables stay
 * shared; only the per-dispatch state is duplicated.
 */
public final class CLDensityProgram implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * How many dispatches may be in flight at once. One, on measurement.
     *
     * <p>The pool was built on the theory that a single serial queue was throttling the device:
     * twelve workers took turns, each paying the fixed per-dispatch cost in series. That theory
     * was wrong, and the numbers are worth keeping because they are counterintuitive. Running
     * 960 requests through the coalescer:
     *
     * <pre>
     *   streams   total    callers/dispatch   throughput
     *         1    91 ms                3.7    17.6 M pos/s
     *         4   113 ms                1.3     4.6 M pos/s
     *         8   113 ms                1.1     2.5 M pos/s
     *        24   141 ms                1.0     0.9 M pos/s
     * </pre>
     *
     * <p>Serialising is what makes callers pile up into one dispatch, and dispatch throughput is
     * close to linear in batch size below about 16k positions -- so 3.7 callers carrying 4489
     * positions beat one caller carrying 1225 by twenty times. Letting dispatches overlap
     * removed the queueing that was producing the batches. The single queue was not throttling
     * the device; it was the only reason the device was being given useful work at all.
     *
     * <p>The pool stays because it is correct and parity-verified, and because it is the thing
     * to raise if the work ever arrives in large units on its own. Until then, one.
     */
    public static final int STREAMS = Math.max(1, Integer.getInteger("c2me.gpu.streams", 1));

    private final CLContext context;
    private final int maxBatch;
    private final Stream[] streams;
    private final java.util.concurrent.ArrayBlockingQueue<Stream> free;

    /**
     * One dispatch's worth of independent state.
     *
     * <p>The staging buffers are allocated once per stream rather than per dispatch: at a few
     * hundred microseconds a dispatch, a malloc/free pair is not noise.
     */
    private static final class Stream {
        final long queue;
        final long kernel;
        final long xBuf;
        final long yBuf;
        final long zBuf;
        final long outBuf;
        final java.nio.ByteBuffer xStage;
        final java.nio.ByteBuffer yStage;
        final java.nio.ByteBuffer zStage;
        final java.nio.ByteBuffer outStage;

        Stream(long queue, long kernel, long xBuf, long yBuf, long zBuf, long outBuf,
               int maxBatch, int graphs) {
            this.queue = queue;
            this.kernel = kernel;
            this.xBuf = xBuf;
            this.yBuf = yBuf;
            this.zBuf = zBuf;
            this.outBuf = outBuf;
            this.xStage = org.lwjgl.system.MemoryUtil.memAlloc(maxBatch * 4);
            this.yStage = org.lwjgl.system.MemoryUtil.memAlloc(maxBatch * 4);
            this.zStage = org.lwjgl.system.MemoryUtil.memAlloc(maxBatch * 4);
            this.outStage = org.lwjgl.system.MemoryUtil.memAlloc(maxBatch * graphs * 8);
        }

        void freeStaging() {
            org.lwjgl.system.MemoryUtil.memFree(this.xStage);
            org.lwjgl.system.MemoryUtil.memFree(this.yStage);
            org.lwjgl.system.MemoryUtil.memFree(this.zStage);
            org.lwjgl.system.MemoryUtil.memFree(this.outStage);
        }
    }

    /** Graphs this program evaluates per position; results are graph-major in {@code out}. */
    private final int graphs;

    private CLDensityProgram(CLContext context, Stream[] streams, int maxBatch, int graphs) {
        this.context = context;
        this.streams = streams;
        this.maxBatch = maxBatch;
        this.graphs = graphs;
        this.free = new java.util.concurrent.ArrayBlockingQueue<>(streams.length);
        java.util.Collections.addAll(this.free, streams);
    }

    public static CLDensityProgram compile(CLDevices.DeviceInfo device, AstNode graph, int maxBatch) {
        return compile(device, java.util.List.of(graph), maxBatch);
    }

    /**
     * Compiles one program evaluating all of {@code graphs}, or returns null if any of them
     * contains something with no OpenCL emitter.
     *
     * <p>All-or-nothing on purpose: the caller batches one position set across every graph in
     * one dispatch, and a program evaluating some of them would hand back a result layout the
     * caller has to special-case. One unsupported graph among nine falls back to nine CPU
     * fills, which is the ordinary fallback path and costs nothing extra to reason about.
     *
     * <p>Null rather than an exception because an uncompilable graph is an ordinary outcome --
     * some mod uses a density function nothing has bound yet -- and the caller's job is to fall
     * back. The reason is logged with the offending type names, because a fallback nobody can
     * see is the failure mode that makes this whole feature look installed and inert.
     */
    public static CLDensityProgram compile(CLDevices.DeviceInfo device,
                                           java.util.List<AstNode> graphs, int maxBatch) {
        for (AstNode graph : graphs) {
            java.util.Set<String> unsupported = CLKernelGen.unsupportedTypes(graph);
            if (!unsupported.isEmpty()) {
                LOGGER.info("Density graph stays on CPU; no OpenCL emitter for: {}", unsupported);
                return null;
            }
        }

        CLContext context = null;
        try {
            CLGenContext gen = new CLGenContext();
            String generated = CLKernelGen.generateDispatch(gen, graphs, "c2me_generated");
            LOGGER.info("Generated OpenCL for density graph: {} chars, {} functions from {} distinct sub-graphs",
                    generated.length(), gen.outlinedFunctionCount(), gen.distinctShapeCount());

            context = new CLContext(device);
            // GpuPrecision, not DEFAULT_BUILD_OPTIONS: this is the production path, and the
            // config's parity/precision choice applies here. The binary cache keys on the
            // options string, so each mode caches separately.
            context.buildProgram(CLContext.loadSource("/c2me/gpu/noise.cl")
                            + System.lineSeparator() + generated
                            + System.lineSeparator() + CLContext.loadSource("/c2me/gpu/batch.cl"),
                    GpuPrecision.buildOptions());

            CLNoiseTable noise = gen.noiseTable();
            CLBlendedTable blend = gen.blendedTable();

            // The noise tables are read-only for the whole run, so every stream binds the same
            // device buffers. Only the per-dispatch state below is duplicated.
            long noiseDesc = context.createBuffer(noise.descriptors());
            long noisePerm = context.createBuffer(noise.permutations());
            long noiseMask = context.createBuffer(noise.masks());
            long noiseVals = context.createBuffer(noise.doubles());
            long blendDesc = context.createBuffer(blend.descriptors());
            long blendPerm = context.createBuffer(blend.permutations());
            long blendMask = context.createBuffer(blend.masks());
            long blendVals = context.createBuffer(blend.doubles());
            long simplex = context.createBuffer(gen.simplexPermutations());

            int graphCount = graphs.size();
            Stream[] streams = new Stream[STREAMS];
            for (int i = 0; i < STREAMS; i++) {
                long kernel = context.createKernel("c2me_evaluate_batch");
                long xBuf = context.createInputBuffer(maxBatch * 4);
                long yBuf = context.createInputBuffer(maxBatch * 4);
                long zBuf = context.createInputBuffer(maxBatch * 4);
                long outBuf = context.createOutputBuffer(maxBatch * graphCount);

                // Argument 0, the position count, is per-dispatch; evaluate() sets it while it
                // owns the stream. Everything from 1 up is bound once here.
                int a = 1;
                CL10.clSetKernelArg1p(kernel, a++, xBuf);
                CL10.clSetKernelArg1p(kernel, a++, yBuf);
                CL10.clSetKernelArg1p(kernel, a++, zBuf);
                CL10.clSetKernelArg1p(kernel, a++, noiseDesc);
                CL10.clSetKernelArg1p(kernel, a++, noisePerm);
                CL10.clSetKernelArg1p(kernel, a++, noiseMask);
                CL10.clSetKernelArg1p(kernel, a++, noiseVals);
                CL10.clSetKernelArg1p(kernel, a++, blendDesc);
                CL10.clSetKernelArg1p(kernel, a++, blendPerm);
                CL10.clSetKernelArg1p(kernel, a++, blendMask);
                CL10.clSetKernelArg1p(kernel, a++, blendVals);
                CL10.clSetKernelArg1p(kernel, a++, simplex);
                CL10.clSetKernelArg1p(kernel, a, outBuf);

                streams[i] = new Stream(context.createQueue(), kernel,
                        xBuf, yBuf, zBuf, outBuf, maxBatch, graphCount);
            }

            LOGGER.info("Compiled {} density graph(s) for GPU: {} noise, {} blended noise, {} chars of source, {} streams",
                    graphCount, noise.size(), blend.size(), generated.length(), STREAMS);
            return new CLDensityProgram(context, streams, maxBatch, graphCount);
        } catch (Throwable t) {
            LOGGER.warn("Failed to compile density graph for GPU; staying on CPU", t);
            if (context != null) {
                try {
                    context.close();
                } catch (Throwable ignored) {
                    // already failing; the original cause is what matters
                }
            }
            return null;
        }
    }

    public int maxBatch() {
        return this.maxBatch;
    }

    /** Graphs evaluated per position; {@code out} carries this many blocks of {@code count}. */
    public int graphs() {
        return this.graphs;
    }

    /**
     * Evaluates every graph at {@code count} positions, writing results into {@code out}
     * graph-major: graph g's value at position p lands at {@code out[g * count + p]}.
     *
     * @throws IllegalArgumentException if {@code count} exceeds the batch size this program was
     *         built for -- silently truncating would corrupt terrain rather than merely slow it
     */
    public void evaluate(int[] xs, int[] ys, int[] zs, double[] out, int count) {
        if (count > this.maxBatch) {
            throw new IllegalArgumentException(
                    "Batch of " + count + " exceeds program capacity " + this.maxBatch);
        }
        if (count == 0) return;

        if (PipelineProfile.ENABLED) {
            evaluateProfiled(xs, ys, zs, out, count);
            return;
        }

        // Borrowing blocks only when every stream is busy, which is the point: callers no longer
        // queue behind one another's dispatches on a single serial queue, they run alongside.
        final Stream stream;
        try {
            stream = this.free.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a GPU stream", e);
        }
        try {
            stage(stream.xStage, xs, count);
            stage(stream.yStage, ys, count);
            stage(stream.zStage, zs, count);

            // Queue everything, then block once on the read. Three blocking writes plus a
            // blocking run meant four round trips per dispatch where one will do. The read
            // blocks on this stream's queue alone, so other streams keep running.
            CL10.clSetKernelArg1i(stream.kernel, 0, count);
            this.context.writeAsync(stream.queue, stream.xBuf, stream.xStage);
            this.context.writeAsync(stream.queue, stream.yBuf, stream.yStage);
            this.context.writeAsync(stream.queue, stream.zBuf, stream.zStage);
            // One work item per position; the fused kernel computes every graph per item.
            this.context.enqueue(stream.queue, stream.kernel, count);

            stream.outStage.clear().limit(count * this.graphs * 8);
            this.context.readInto(stream.queue, stream.outBuf, stream.outStage);
            stream.outStage.asDoubleBuffer().get(out, 0, count * this.graphs);
        } finally {
            this.free.add(stream);
        }
    }

    /**
     * The same dispatch, timed stage by stage.
     *
     * <p>A separate path rather than conditionals in the hot one: the timing calls and the five
     * profiling events are themselves overhead, and threading them through the normal path would
     * mean the shipped code carries the cost of a diagnostic nobody is reading.
     */
    private void evaluateProfiled(int[] xs, int[] ys, int[] zs, double[] out, int count) {
        long t0 = System.nanoTime();
        final Stream stream;
        try {
            stream = this.free.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a GPU stream", e);
        }
        long t1 = System.nanoTime();
        PipelineProfile.addHost(PipelineProfile.HOST_WAIT_STREAM, t1 - t0);

        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            org.lwjgl.PointerBuffer write = stack.mallocPointer(1);
            org.lwjgl.PointerBuffer run = stack.mallocPointer(1);
            org.lwjgl.PointerBuffer read = stack.mallocPointer(1);

            stage(stream.xStage, xs, count);
            stage(stream.yStage, ys, count);
            stage(stream.zStage, zs, count);
            long t2 = System.nanoTime();
            PipelineProfile.addHost(PipelineProfile.HOST_STAGE_IN, t2 - t1);

            // Only the last upload carries an event; the three are back to back on one queue, so
            // one of them stands for the upload cost without tripling the timestamp overhead.
            CL10.clSetKernelArg1i(stream.kernel, 0, count);
            this.context.writeAsync(stream.queue, stream.xBuf, stream.xStage);
            this.context.writeAsync(stream.queue, stream.yBuf, stream.yStage);
            this.context.writeAsync(stream.queue, stream.zBuf, stream.zStage, write);
            this.context.enqueue(stream.queue, stream.kernel, count, run);
            stream.outStage.clear().limit(count * this.graphs * 8);
            long t3 = System.nanoTime();
            PipelineProfile.addHost(PipelineProfile.HOST_ENQUEUE, t3 - t2);

            this.context.readInto(stream.queue, stream.outBuf, stream.outStage, read);
            long t4 = System.nanoTime();
            PipelineProfile.addHost(PipelineProfile.HOST_WAIT_RESULT, t4 - t3);

            stream.outStage.asDoubleBuffer().get(out, 0, count * this.graphs);
            PipelineProfile.addHost(PipelineProfile.HOST_COPY_OUT, System.nanoTime() - t4);

            long writeEvent = write.get(0);
            long runEvent = run.get(0);
            long readEvent = read.get(0);
            PipelineProfile.addDevice(PipelineProfile.DEV_WRITE,
                    CLContext.eventDuration(writeEvent));
            PipelineProfile.addDevice(PipelineProfile.DEV_KERNEL,
                    CLContext.eventDuration(runEvent));
            PipelineProfile.addDevice(PipelineProfile.DEV_READ,
                    CLContext.eventDuration(readEvent));
            // Measured on the kernel: how long it waited between being asked for and starting.
            PipelineProfile.addDevice(PipelineProfile.DEV_LATENCY,
                    CLContext.eventLatency(runEvent));
            CL10.clReleaseEvent(writeEvent);
            CL10.clReleaseEvent(runEvent);
            CL10.clReleaseEvent(readEvent);
            PipelineProfile.countDispatch(count * this.graphs);
        } finally {
            this.free.add(stream);
        }
    }

    private static void stage(java.nio.ByteBuffer staging, int[] data, int count) {
        staging.clear().limit(count * 4);
        staging.asIntBuffer().put(data, 0, count);
    }

    @Override
    public void close() {
        for (Stream stream : this.streams) {
            stream.freeStaging();
        }
        // The context owns the queues, kernels and buffers themselves.
        this.context.close();
    }
}
