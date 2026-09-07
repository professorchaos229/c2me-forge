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

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The code-generator checks that run without the game.
 *
 * <p>{@code ./gradlew :c2me-opts-accel-gpu:checkCodegen}
 *
 * <p>Split from {@link NoiseParityMain} because of what each can prove where. The noise checks
 * read Minecraft's sampler internals through interfaces a mixin implements, so outside the game
 * they cannot run at all -- and making them skip quietly there would turn that harness into one
 * that reports success without checking anything. The generator checks use a graph with no noise
 * in it, so they are exactly the part that does work standalone, and separating them keeps both
 * signals honest: this task genuinely passes or fails, and the noise task still fails loudly
 * when it is run somewhere it cannot verify.
 *
 * <p>What that buys is a gate on generator changes measured in seconds. The alternative is
 * generating a world, and the generator is the component whose defects have twice been found
 * only after a long run against real terrain.
 */
public final class CodegenParityMain {

    private CodegenParityMain() {
    }

    public static void main(String[] args) {
        CLDevices.DeviceInfo device = CLDevices.select();
        if (device == null) {
            System.err.println("No usable OpenCL device; cannot check the generator.");
            System.exit(2);
            return;
        }
        System.out.println("Device: " + device);

        List<int[]> positions = new ArrayList<>();
        Random rng = new Random(0x5EEDL);
        for (int i = 0; i < 4096; i++) {
            positions.add(new int[]{
                    rng.nextInt(2_000_000) - 1_000_000,
                    rng.nextInt(384) - 64,
                    rng.nextInt(2_000_000) - 1_000_000,
            });
        }
        // Coordinates where the spline and range-choice boundaries fall, which random sampling
        // over a two-million-block range will essentially never hit.
        for (int y : new int[]{-64, 0, 63, 319}) {
            for (int x = -80; x <= 80; x++) {
                positions.add(new int[]{x, y, 0});
                positions.add(new int[]{0, y, x});
            }
        }

        boolean codegenOk = report("codegen  ", () -> {
            CLNoiseParityCheck.Result r = GeneratedKernelCheck.run(device, positions);
            return new OutliningParityCheck.Result(r.exact(), r.toString());
        });
        boolean outliningOk = report("outlining", () -> OutliningParityCheck.run(device, positions));
        boolean flatCacheOk = report("flatcache", () -> {
            CLNoiseParityCheck.Result r = FlatCacheParityCheck.run(device, positions);
            return new OutliningParityCheck.Result(r.exact(), r.toString());
        });

        System.exit(codegenOk && outliningOk && flatCacheOk ? 0 : 1);
    }

    /** Runs one check, reporting a thrown exception as a failure rather than letting it abort. */
    private static boolean report(String name, Check check) {
        try {
            OutliningParityCheck.Result result = check.run();
            System.out.println(name + ": " + result.detail());
            return result.ok();
        } catch (Throwable t) {
            // Not "skipped": everything here is meant to run in this environment, so an
            // exception is the check failing.
            System.out.println(name + ": FAILED (" + t + ")");
            t.printStackTrace(System.out);
            return false;
        }
    }

    private interface Check {
        OutliningParityCheck.Result run() throws Exception;
    }
}
