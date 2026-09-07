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

import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A live OpenCL context: command queue, compiled program, and the buffers handed to kernels.
 *
 * <p>Deliberately small. It exists to make kernels runnable and, above all, verifiable --
 * everything here is in service of being able to compare GPU output against Minecraft's own
 * CPU result before any of it is wired into worldgen.
 */
public final class CLContext implements AutoCloseable {

    /**
     * Build options required for bit-exact parity with Java.
     *
     * <p>{@code -cl-fp32-correctly-rounded-divide-sqrt} is not optional. OpenCL allows float
     * division and sqrt up to 2.5 ulp of error by default; Java's are correctly rounded. The
     * noise path is double throughout so it never noticed, but splines are float, and the
     * difference showed up as a 1-ulp divergence in the spline interpolation parameter.
     *
     * <p>Contraction is disabled in the source with {@code #pragma OPENCL FP_CONTRACT OFF}
     * rather than here, so it applies regardless of what a caller passes.
     */
    /**
     * Build kernels in single precision instead of double.
     *
     * <p>A measurement, not a feature. It answers how much of a kernel's cost is double-precision
     * arithmetic -- consumer RDNA3 runs fp64 at a small fraction of fp32 -- and the answer decides
     * whether that is worth designing around.
     *
     * <p>It does not produce Minecraft's terrain. Every parity guarantee in this module is void
     * while it is set, and a world generated with it will not line up with one generated without,
     * nor with the chunks its own CPU fallback produces in the same session.
     */
    public static final boolean SINGLE_PRECISION = Boolean.getBoolean("c2me.gpu.fp32");

    /**
     * {@code -cl-single-precision-constant} is doing real work in the float build: without it
     * every literal in the source stays a double and drags the expression around it back to
     * double, leaving a kernel that measures like the one it was meant to replace.
     */
    public static final String DEFAULT_BUILD_OPTIONS =
            System.getProperty("c2me.gpu.clBuildOptions",
                    SINGLE_PRECISION
                            ? "-cl-fp32-correctly-rounded-divide-sqrt -DC2ME_REAL=float "
                                    + "-cl-single-precision-constant"
                            : "-cl-fp32-correctly-rounded-divide-sqrt");

    private final long context;
    private final long queue;
    private final long device;
    private long program;
    private final List<Long> buffers = new ArrayList<>();
    private final List<Long> kernels = new ArrayList<>();
    private final List<Long> extraQueues = new ArrayList<>();

    public CLContext(CLDevices.DeviceInfo info) {
        this.device = info.deviceId();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer props = stack.mallocPointer(3);
            props.put(0, CL10.CL_CONTEXT_PLATFORM).put(1, info.platformId()).put(2, 0);
            IntBuffer err = stack.mallocInt(1);
            this.context = CL10.clCreateContext(props, info.deviceId(), null, 0L, err);
            check(err.get(0), "clCreateContext");
            this.queue = CL10.clCreateCommandQueue(this.context, info.deviceId(), 0L, err);
            check(err.get(0), "clCreateCommandQueue");
        }
    }

    /**
     * An additional command queue, so dispatches from different worker threads can overlap.
     *
     * <p>Everything used to share the one queue created above, and every dispatch ended with
     * clFinish -- which waits for the whole queue, not for that dispatch. Twelve worker threads
     * therefore took turns on the device: each paid the fixed ~180us of a dispatch in series,
     * and no two requests were ever in flight together. That is what made batching look
     * hopeless, because there was never a window in which a second caller could join.
     *
     * <p>A queue alone is not enough to make dispatches independent -- whoever uses this needs
     * its own buffers and its own kernel object too, since kernel arguments are bound per
     * object and the buffers would otherwise be written by two dispatches at once. See
     * CLDensityProgram.Stream.
     */
    public long createQueue() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            // Profiling costs the driver a pair of timestamps per command, so it is only asked
            // for when something is going to read them.
            long props = PipelineProfile.ENABLED ? CL10.CL_QUEUE_PROFILING_ENABLE : 0L;
            long q = CL10.clCreateCommandQueue(this.context, this.device, props, err);
            check(err.get(0), "clCreateCommandQueue(extra)");
            synchronized (this.extraQueues) {
                this.extraQueues.add(q);
            }
            return q;
        }
    }

    /**
     * Uploads on a caller-chosen queue. See {@link #writeAsync(long, ByteBuffer)}.
     *
     * @param events when profiling, receives the event for this command; caller must release it
     */
    public void writeAsync(long queue, long buffer, ByteBuffer staging, PointerBuffer events) {
        check(CL10.clEnqueueWriteBuffer(queue, buffer, false, 0, staging, null, events),
                "clEnqueueWriteBuffer");
    }

    public void writeAsync(long queue, long buffer, ByteBuffer staging) {
        writeAsync(queue, buffer, staging, null);
    }

    /** Blocking read on a caller-chosen queue. Waits only for that queue's work. */
    public void readInto(long queue, long buffer, ByteBuffer staging, PointerBuffer events) {
        check(CL10.clEnqueueReadBuffer(queue, buffer, true, 0, staging, null, events),
                "clEnqueueReadBuffer");
    }

    public void readInto(long queue, long buffer, ByteBuffer staging) {
        readInto(queue, buffer, staging, null);
    }

    /** Enqueues on a caller-chosen queue, without waiting. */
    public void enqueue(long queue, long kernel, int globalSize, PointerBuffer events) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer global = stack.mallocPointer(1).put(0, globalSize);
            check(CL10.clEnqueueNDRangeKernel(queue, kernel, 1, null, global, null, null, events),
                    "clEnqueueNDRangeKernel");
        }
    }

    public void enqueue(long queue, long kernel, int globalSize) {
        enqueue(queue, kernel, globalSize, null);
    }

    /** {@code CL_PROFILING_COMMAND_END - CL_PROFILING_COMMAND_START}, in nanoseconds. */
    public static long eventDuration(long event) {
        return eventStamp(event, CL10.CL_PROFILING_COMMAND_END)
                - eventStamp(event, CL10.CL_PROFILING_COMMAND_START);
    }

    /** How long the command sat between being queued and starting on the device. */
    public static long eventLatency(long event) {
        return eventStamp(event, CL10.CL_PROFILING_COMMAND_START)
                - eventStamp(event, CL10.CL_PROFILING_COMMAND_QUEUED);
    }

    private static long eventStamp(long event, int what) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            java.nio.LongBuffer out = stack.mallocLong(1);
            check(CL10.clGetEventProfilingInfo(event, what, out, null),
                    "clGetEventProfilingInfo");
            return out.get(0);
        }
    }

    /** Reads the bundled OpenCL sources from the mod jar. */
    public static String loadSource(String resource) {
        try (InputStream in = CLContext.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Missing OpenCL source: " + resource);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read OpenCL source: " + resource, e);
        }
    }

    /**
     * Compiles a program.
     *
     * <p>Build failures surface the driver's full build log. That log is the only thing that
     * makes an OpenCL compile error diagnosable, and losing it turns a five-minute fix into a
     * guessing game.
     */
    /**
     * Builds {@code source}, reusing a cached binary for it when there is one.
     *
     * <p>The cached path is attempted first and is allowed to fail for any reason at all -- a
     * driver update, a corrupt file, a device that will not accept its own output. Every failure
     * falls through to compiling from source, which is what would have happened without a cache,
     * so the worst case is a wasted file read.
     */
    public void buildProgram(String source, String options) {
        java.nio.file.Path cacheFile =
                KernelBinaryCache.fileFor(cacheKey(), options, source);

        byte[] cached = KernelBinaryCache.read(cacheFile);
        if (cached != null && buildFromBinary(cached, options)) return;
        if (cached != null) {
            // The driver would not take it. Remove it rather than reading it again every load.
            KernelBinaryCache.discard(cacheFile);
        }

        buildFromSource(source, options);
        KernelBinaryCache.write(cacheFile, programBinary());
    }

    /**
     * Writes the generated kernel out, and optionally stops before compiling it.
     *
     * <p>Two questions need the source rather than the binary, and both were unanswerable while the
     * only way to see a kernel was to wait for one to build. On this pack the full overworld graph
     * had not finished compiling after fifty minutes
     * ({@code docs/gpu-first-real-terrain-run.md}), so "look at what we are asking the driver to
     * do" was itself blocked on the thing being diagnosed.
     *
     * <ul>
     *   <li>How large is the kernel, and how much of it is branching? Divergent branches serialise
     *       lanes within a wavefront, so the branch-to-arithmetic ratio decides whether the GPU's
     *       advantage on branchless noise survives the graph wrapped around it.</li>
     *   <li>Is compile time a function of size, and which parts drive it?</li>
     * </ul>
     *
     * <p>{@code -Dc2me.gpu.dumpKernelSource=<dir>} writes each kernel there;
     * {@code -Dc2me.gpu.skipKernelBuild=true} returns without calling the compiler, which makes
     * inspecting a graph cost seconds instead of an unknown number of hours.
     */
    private void dumpSourceIfAsked(String source) {
        String dir = System.getProperty("c2me.gpu.dumpKernelSource");
        if (dir == null) return;
        try {
            java.nio.file.Path out = java.nio.file.Path.of(dir);
            java.nio.file.Files.createDirectories(out);
            java.nio.file.Path file = out.resolve(
                    "kernel-" + Integer.toHexString(source.hashCode()) + ".cl");
            java.nio.file.Files.writeString(file, source);
            org.slf4j.LoggerFactory.getLogger("C2ME GPU")
                    .info("Wrote {} characters of OpenCL to {}", source.length(), file);
        } catch (Throwable t) {
            org.slf4j.LoggerFactory.getLogger("C2ME GPU")
                    .warn("Could not dump kernel source", t);
        }
    }

    private void buildFromSource(String source, String options) {
        dumpSourceIfAsked(source);
        if (Boolean.getBoolean("c2me.gpu.skipKernelBuild")) {
            throw new IllegalStateException(
                    "kernel build skipped by c2me.gpu.skipKernelBuild; source was dumped");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            this.program = CL10.clCreateProgramWithSource(this.context, source, err);
            check(err.get(0), "clCreateProgramWithSource");

            int result = CL10.clBuildProgram(this.program, this.device, options == null ? "" : options, null, 0L);
            if (result != CL10.CL_SUCCESS) {
                throw new IllegalStateException("OpenCL program build failed (" + result + "):\n"
                        + getBuildLog());
            }
        }
    }

    /** @return true if the binary was accepted and built */
    private boolean buildFromBinary(byte[] binary, String options) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            IntBuffer binaryStatus = stack.mallocInt(1);
            PointerBuffer devices = stack.mallocPointer(1).put(0, this.device);
            ByteBuffer buffer = MemoryUtil.memAlloc(binary.length);
            try {
                buffer.put(binary).flip();
                PointerBuffer lengths = stack.mallocPointer(1).put(0, binary.length);
                PointerBuffer binaries = stack.mallocPointer(1).put(0, buffer);
                long candidate = CL10.clCreateProgramWithBinary(this.context, devices, lengths,
                        binaries, binaryStatus, err);
                if (err.get(0) != CL10.CL_SUCCESS || binaryStatus.get(0) != CL10.CL_SUCCESS
                        || candidate == 0L) {
                    if (candidate != 0L) CL10.clReleaseProgram(candidate);
                    return false;
                }
                // Still has to be built: for a binary this is a link rather than a compile, and
                // it is where a driver that changed under us finally says so.
                if (CL10.clBuildProgram(candidate, this.device, options == null ? "" : options,
                        null, 0L) != CL10.CL_SUCCESS) {
                    CL10.clReleaseProgram(candidate);
                    return false;
                }
                this.program = candidate;
                return true;
            } finally {
                MemoryUtil.memFree(buffer);
            }
        } catch (Throwable t) {
            return false;
        }
    }

    /** The compiled program's device binary, or null if the driver will not hand one over. */
    byte[] programBinary() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer sizes = stack.mallocPointer(1);
            if (CL10.clGetProgramInfo(this.program, CL10.CL_PROGRAM_BINARY_SIZES, sizes, null)
                    != CL10.CL_SUCCESS) {
                return null;
            }
            int size = (int) sizes.get(0);
            if (size <= 0) return null;

            ByteBuffer binary = MemoryUtil.memAlloc(size);
            try {
                PointerBuffer pointers = stack.mallocPointer(1).put(0, binary);
                if (CL10.clGetProgramInfo(this.program, CL10.CL_PROGRAM_BINARIES, pointers, null)
                        != CL10.CL_SUCCESS) {
                    return null;
                }
                byte[] out = new byte[size];
                binary.get(out);
                return out;
            } finally {
                MemoryUtil.memFree(binary);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Identifies the device precisely enough that a binary built for it stays valid.
     *
     * <p>The driver version is the part that is easy to forget and expensive to omit: AMD's
     * binaries are tied to the compiler that produced them, and a driver update silently
     * invalidates every one of them.
     */
    private String cacheKey() {
        return CLDevices.describeForCache(this.device);
    }

    public String getBuildLog() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer size = stack.mallocPointer(1);
            CL10.clGetProgramBuildInfo(this.program, this.device, CL10.CL_PROGRAM_BUILD_LOG,
                    (ByteBuffer) null, size);
            ByteBuffer log = MemoryUtil.memAlloc((int) size.get(0));
            try {
                CL10.clGetProgramBuildInfo(this.program, this.device, CL10.CL_PROGRAM_BUILD_LOG, log, null);
                return MemoryUtil.memUTF8(log, (int) size.get(0) - 1);
            } finally {
                MemoryUtil.memFree(log);
            }
        } catch (Throwable t) {
            return "<could not read build log: " + t + ">";
        }
    }

    public long createKernel(String name) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            long kernel = CL10.clCreateKernel(this.program, name, err);
            check(err.get(0), "clCreateKernel(" + name + ")");
            this.kernels.add(kernel);
            return kernel;
        }
    }

    // OpenCL rejects a zero-size buffer (CL_INVALID_BUFFER_SIZE), and empty tables are normal:
    // a graph that references no noise has nothing to upload. One padding element keeps the
    // kernel signature uniform without the caller having to special-case it.
    public long createBuffer(byte[] data) {
        ByteBuffer buf = MemoryUtil.memAlloc(Math.max(1, data.length));
        try {
            buf.put(data);
            if (data.length == 0) buf.put((byte) 0);
            buf.flip();
            return createBuffer(buf, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    public long createBuffer(double[] data) {
        ByteBuffer buf = MemoryUtil.memAlloc(Math.max(8, data.length * 8));
        try {
            DoubleBuffer view = buf.asDoubleBuffer();
            view.put(data);
            if (data.length == 0) view.put(0.0);
            view.flip();
            buf.limit(view.limit() * 8);
            return createBuffer(buf, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    public long createBuffer(float[] data) {
        ByteBuffer buf = MemoryUtil.memAlloc(Math.max(4, data.length * 4));
        try {
            java.nio.FloatBuffer view = buf.asFloatBuffer();
            view.put(data);
            if (data.length == 0) view.put(0.0f);
            view.flip();
            buf.limit(view.limit() * 4);
            return createBuffer(buf, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    public long createBuffer(int[] data) {
        ByteBuffer buf = MemoryUtil.memAlloc(Math.max(4, data.length * 4));
        try {
            java.nio.IntBuffer view = buf.asIntBuffer();
            view.put(data);
            if (data.length == 0) view.put(0);
            view.flip();
            buf.limit(view.limit() * 4);
            return createBuffer(buf, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    /** Sets every int of a buffer to one value, on the queue, before whatever follows. */
    public void fillInts(long queue, long buffer, int value, int count) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer pattern = stack.malloc(4);
            pattern.putInt(0, value);
            check(org.lwjgl.opencl.CL12.clEnqueueFillBuffer(queue, buffer, pattern, 0L,
                    (long) count * 4L, null, null), "clEnqueueFillBuffer");
        }
    }

    /** A read-only device buffer holding exactly the bytes of the staging buffer. */
    public long createBufferFromBytes(ByteBuffer staging) {
        return createBuffer(staging, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR);
    }

    /** A device-resident buffer that starts as all zeros: a hash table's empty state. */
    public long createZeroedDeviceBuffer(long bytes) {
        ByteBuffer zeros = MemoryUtil.memCalloc(1, (int) Math.max(1, bytes));
        try {
            return createBuffer(zeros, CL10.CL_MEM_READ_WRITE | CL10.CL_MEM_COPY_HOST_PTR);
        } finally {
            MemoryUtil.memFree(zeros);
        }
    }

    /** Device-resident scratch: written by one kernel, read by the next, never uploaded. */
    public long createDeviceBuffer(int bytes) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            long mem = CL10.clCreateBuffer(this.context, CL10.CL_MEM_READ_WRITE,
                    Math.max(1, bytes), err);
            check(err.get(0), "clCreateBuffer(device)");
            this.buffers.add(mem);
            return mem;
        }
    }

    /** Reusable device-side input buffer, written per dispatch rather than reallocated. */
    public long createInputBuffer(int bytes) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            long mem = CL10.clCreateBuffer(this.context, CL10.CL_MEM_READ_ONLY,
                    Math.max(1, bytes), err);
            check(err.get(0), "clCreateBuffer(input)");
            this.buffers.add(mem);
            return mem;
        }
    }

    /**
     * Uploads from caller-owned native staging memory, without blocking.
     *
     * <p>Non-blocking, and the staging buffer belongs to the caller, because both matter at
     * this call rate: a malloc/free per transfer and a round trip per transfer were together
     * most of the per-dispatch cost. The caller must not touch the staging buffer again until
     * {@link #finish()} returns.
     */
    public void writeAsync(long buffer, ByteBuffer staging) {
        check(CL10.clEnqueueWriteBuffer(this.queue, buffer, false, 0, staging, null, null),
                "clEnqueueWriteBuffer");
    }

    /** Blocking read into caller-owned native staging memory. */
    public void readInto(long buffer, ByteBuffer staging) {
        check(CL10.clEnqueueReadBuffer(this.queue, buffer, true, 0, staging, null, null),
                "clEnqueueReadBuffer");
    }

    public void finish() {
        check(CL10.clFinish(this.queue), "clFinish");
    }

    /** Enqueues without waiting; pair with {@link #finish()} or a blocking read. */
    public void enqueue(long kernel, int globalSize) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer global = stack.mallocPointer(1).put(0, globalSize);
            check(CL10.clEnqueueNDRangeKernel(this.queue, kernel, 1, null, global, null, null, null),
                    "clEnqueueNDRangeKernel");
        }
    }

    public long createOutputBuffer(int doubleCount) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            long mem = CL10.clCreateBuffer(this.context, CL10.CL_MEM_WRITE_ONLY,
                    (long) doubleCount * 8, err);
            check(err.get(0), "clCreateBuffer(output)");
            this.buffers.add(mem);
            return mem;
        }
    }

    private long createBuffer(ByteBuffer data, int flags) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer err = stack.mallocInt(1);
            long mem = CL10.clCreateBuffer(this.context, flags, data, err);
            check(err.get(0), "clCreateBuffer");
            this.buffers.add(mem);
            return mem;
        }
    }

    public void run(long kernel, int globalSize) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer global = stack.mallocPointer(1).put(0, globalSize);
            check(CL10.clEnqueueNDRangeKernel(this.queue, kernel, 1, null, global, null, null, null),
                    "clEnqueueNDRangeKernel");
            check(CL10.clFinish(this.queue), "clFinish");
        }
    }

    public double[] readDoubles(long buffer, int count) {
        ByteBuffer out = MemoryUtil.memAlloc(count * 8);
        try {
            check(CL10.clEnqueueReadBuffer(this.queue, buffer, true, 0, out, null, null),
                    "clEnqueueReadBuffer");
            double[] result = new double[count];
            out.asDoubleBuffer().get(result);
            return result;
        } finally {
            MemoryUtil.memFree(out);
        }
    }

    private static void check(int err, String what) {
        if (err != CL10.CL_SUCCESS) {
            throw new IllegalStateException("OpenCL error " + err + " in " + what);
        }
    }

    @Override
    public void close() {
        for (long kernel : this.kernels) CL10.clReleaseKernel(kernel);
        for (long buffer : this.buffers) CL10.clReleaseMemObject(buffer);
        if (this.program != 0L) CL10.clReleaseProgram(this.program);
        synchronized (this.extraQueues) {
            for (long q : this.extraQueues) {
                CL10.clReleaseCommandQueue(q);
            }
            this.extraQueues.clear();
        }
        CL10.clReleaseCommandQueue(this.queue);
        CL10.clReleaseContext(this.context);
    }
}
