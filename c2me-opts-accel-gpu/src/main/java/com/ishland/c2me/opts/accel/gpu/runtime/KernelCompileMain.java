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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Compiles a dumped kernel and reports how long the driver took.
 *
 * <p>{@code ./gradlew :c2me-opts-accel-gpu:compileKernel -Pkernel=path/to/kernel.cl}
 *
 * <p>Exists because the question "will the driver compile this" had, until now, only one way to
 * ask it: boot a modded server, generate a world, run the benchmark, and wait -- with the answer
 * arriving somewhere between two minutes and never. That loop is far too slow to tune a code
 * generator against, and the compile is the thing being tuned.
 *
 * <p>Takes the file as dumped by {@code -Dc2me.gpu.dumpKernelSource}, which is already the
 * complete translation unit including the shared noise library, so nothing has to be
 * reconstructed here and what is measured is exactly what the game would hand the driver.
 */
public final class KernelCompileMain {

    private KernelCompileMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: KernelCompileMain <kernel.cl> [timeoutSeconds]");
            System.exit(2);
            return;
        }
        Path path = Path.of(args[0]);
        long timeoutSeconds = args.length > 1 ? Long.parseLong(args[1]) : 1800L;
        String source = Files.readString(path, StandardCharsets.UTF_8);
        System.out.printf("Source: %s (%,d chars, %,d lines)%n",
                path, source.length(), source.lines().count());

        CLDevices.DeviceInfo device = CLDevices.select();
        if (device == null) {
            System.err.println("No usable OpenCL device.");
            System.exit(2);
            return;
        }
        System.out.println("Device: " + device);

        // On its own thread so a driver that never returns can be reported as such rather than
        // hanging the process with no output, which is how the previous attempts ended.
        Thread worker = new Thread(() -> {
            long start = System.nanoTime();
            try (CLContext cl = new CLContext(device)) {
                cl.buildProgram(source, CLContext.DEFAULT_BUILD_OPTIONS);
                System.out.printf("BUILD OK in %.1f s%n", (System.nanoTime() - start) / 1e9);
                String log = cl.getBuildLog().trim();
                if (!log.isEmpty()) System.out.println("Build log:\n" + log);

                // The compiled binary, for tools/amdgpu_meta.py: register counts, spills and
                // machine-code size are the compiler's own account of what it made of this
                // source, and they are why a kernel is slow when the timing alone cannot say.
                byte[] binary = cl.programBinary();
                if (binary != null) {
                    Path out = Path.of(path + ".bin");
                    Files.write(out, binary);
                    System.out.printf("Binary: %s (%,d bytes)%n", out, binary.length);
                }
            } catch (Throwable t) {
                System.out.printf("BUILD FAILED after %.1f s: %s%n",
                        (System.nanoTime() - start) / 1e9, t);
            }
        }, "kernel-compile");
        worker.setDaemon(true);
        worker.start();
        worker.join(timeoutSeconds * 1000L);
        if (worker.isAlive()) {
            System.out.printf("STILL COMPILING after %d s; giving up.%n", timeoutSeconds);
            System.exit(1);
        }
    }
}
