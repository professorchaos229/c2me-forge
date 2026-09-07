package com.ishland.c2me.opts.accel.gpu.runtime;

import com.ishland.c2me.opts.dfc.common.ast.AstNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.DoubleSupplier;

/**
 * Answers one question with numbers: should this machine turn GPU acceleration on?
 *
 * <p>The honest answer depends on two things that vary per machine and per world, and guessing
 * either wrong reverses the conclusion:
 *
 * <ul>
 *   <li><b>How large a dispatch is.</b> A dispatch costs a fixed ~180us on the measured hardware
 *       regardless of size, so throughput is near-linear in batch size until that cost stops
 *       dominating. At the ~1200 positions one chunk's interpolator grid produces, the GPU runs
 *       at a few percent of what it reaches at 262144.</li>
 *   <li><b>How many CPU threads it is competing with.</b> The GPU is not racing one core. It is
 *       racing every worldgen thread at once, so the comparison is GPU throughput against the
 *       per-thread rate multiplied by the worker count.</li>
 * </ul>
 *
 * <p>Both are measured here rather than assumed, and the verdict states which side won and by
 * how much. A recommendation without those numbers would be worth very little, so the report
 * prints them whichever way it lands.
 */
public final class GpuAdvisor {

    /** Batch sizes swept. The low end is what worldgen actually produces today. */
    private static final int[] BATCHES = {1_024, 4_096, 16_384, 65_536, 262_144};

    /** Positions a single chunk's interpolator grid works out to, near enough. */
    public static final int CHUNK_GRID_POSITIONS = 1_200;

    private GpuAdvisor() {
    }

    /** One line of the sweep. */
    public record Point(int batch, double gpuMillionPerSecond, double microsPerDispatch) {
    }

    public record Result(String device,
                         List<Point> sweep,
                         double cpuMillionPerSecondPerThread,
                         int workers,
                         double observedPositionsPerDispatch,
                         boolean syntheticGraph) {

        /** GPU throughput at whatever dispatch size worldgen is actually producing. */
        public double gpuAtObservedBatch() {
            return interpolate(this.observedPositionsPerDispatch);
        }

        public double cpuAggregate() {
            return this.cpuMillionPerSecondPerThread * this.workers;
        }

        public boolean recommendEnable() {
            return gpuAtObservedBatch() > cpuAggregate();
        }

        /**
         * Reads the sweep at an arbitrary batch size.
         *
         * <p>Linear between measured points, clamped at the ends. Throughput really is close to
         * linear in batch size below the knee, which is the region worldgen sits in, so this is
         * a fair reading rather than a convenient one.
         */
        private double interpolate(double batch) {
            if (this.sweep.isEmpty()) return 0.0;
            Point first = this.sweep.get(0);
            if (batch <= first.batch()) {
                return first.gpuMillionPerSecond() * (batch / first.batch());
            }
            for (int i = 1; i < this.sweep.size(); i++) {
                Point lo = this.sweep.get(i - 1);
                Point hi = this.sweep.get(i);
                if (batch <= hi.batch()) {
                    double t = (batch - lo.batch()) / (double) (hi.batch() - lo.batch());
                    return lo.gpuMillionPerSecond()
                            + t * (hi.gpuMillionPerSecond() - lo.gpuMillionPerSecond());
                }
            }
            return this.sweep.get(this.sweep.size() - 1).gpuMillionPerSecond();
        }
    }

    /**
     * Measures the GPU sweep and a single-threaded CPU baseline over the same graph.
     *
     * @param cpuReference evaluates one position on the CPU; must compute what the kernel does,
     *                     or the comparison is between two different workloads
     */
    public static Result measure(CLDevices.DeviceInfo device, AstNode graph,
                                 PositionFunction cpuReference, int workers,
                                 double observedPositionsPerDispatch, boolean synthetic) {
        int max = BATCHES[BATCHES.length - 1];
        int[] xs = new int[max];
        int[] ys = new int[max];
        int[] zs = new int[max];
        Random rng = new Random(20260826L);
        for (int i = 0; i < max; i++) {
            xs[i] = rng.nextInt(2_000_000) - 1_000_000;
            ys[i] = rng.nextInt(384) - 64;
            zs[i] = rng.nextInt(2_000_000) - 1_000_000;
        }

        List<Point> sweep = new ArrayList<>();
        try (CLDensityProgram program = CLDensityProgram.compile(device, graph, max)) {
            if (program == null) {
                return new Result(device == null ? "none" : device.toString(), sweep, 0, workers,
                        observedPositionsPerDispatch, synthetic);
            }
            double[] out = new double[max];
            for (int size : BATCHES) {
                for (int i = 0; i < 4; i++) program.evaluate(xs, ys, zs, out, size);
                int reps = size >= 262_144 ? 16 : 64;
                long start = System.nanoTime();
                for (int i = 0; i < reps; i++) program.evaluate(xs, ys, zs, out, size);
                long elapsed = System.nanoTime() - start;
                sweep.add(new Point(size,
                        (double) size * reps / (elapsed / 1e9) / 1e6,
                        elapsed / (double) reps / 1000.0));
            }
        } catch (Throwable t) {
            // A device that cannot run the sweep is a device that should not be enabled; the
            // empty sweep produces exactly that verdict rather than an exception.
            return new Result(String.valueOf(t), sweep, 0, workers,
                    observedPositionsPerDispatch, synthetic);
        }

        double cpu = measureCpu(cpuReference, xs, ys, zs);
        return new Result(device.toString(), sweep, cpu, workers,
                observedPositionsPerDispatch, synthetic);
    }

    private static double measureCpu(PositionFunction reference, int[] xs, int[] ys, int[] zs) {
        int n = 200_000;
        double sink = 0;
        for (int i = 0; i < n; i++) sink += reference.apply(xs[i], ys[i], zs[i]);  // warm up
        long start = System.nanoTime();
        for (int i = 0; i < n; i++) sink += reference.apply(xs[i], ys[i], zs[i]);
        long elapsed = System.nanoTime() - start;
        if (sink == Double.MIN_VALUE) System.out.print("");  // keep the loop alive
        return n / (elapsed / 1e9) / 1e6;
    }

    public static String report(Result r) {
        StringBuilder sb = new StringBuilder();
        sb.append("C2ME GPU benchmark\n");
        sb.append("  device: ").append(r.device()).append('\n');
        if (r.sweep().isEmpty()) {
            sb.append("  the device could not run the benchmark kernel.\n");
            sb.append("  VERDICT: leave GPU acceleration OFF.\n");
            return sb.toString();
        }
        sb.append("  dispatch scaling:\n");
        for (Point p : r.sweep()) {
            sb.append(String.format(Locale.ROOT, "    %9d pos  %8.1f M pos/s  (%7.1f us/dispatch)%n",
                    p.batch(), p.gpuMillionPerSecond(), p.microsPerDispatch()));
        }
        sb.append(String.format(Locale.ROOT,
                "  CPU: %.1f M pos/s per thread, %d worldgen threads -> %.1f M pos/s together%n",
                r.cpuMillionPerSecondPerThread(), r.workers(), r.cpuAggregate()));
        sb.append(String.format(Locale.ROOT,
                "  worldgen dispatches carry about %.0f positions -> GPU %.1f M pos/s there%n",
                r.observedPositionsPerDispatch(), r.gpuAtObservedBatch()));

        double ratio = r.cpuAggregate() == 0 ? 0 : r.gpuAtObservedBatch() / r.cpuAggregate();
        if (r.recommendEnable()) {
            sb.append(String.format(Locale.ROOT,
                    "  VERDICT: enable it -- about %.1fx the CPU at the batch size in use.%n", ratio));
        } else {
            sb.append(String.format(Locale.ROOT,
                    "  VERDICT: leave it OFF -- about %.2fx the CPU at the batch size in use,%n"
                            + "           so it would take work away from threads that do it faster.%n",
                    ratio));
            double best = r.sweep().get(r.sweep().size() - 1).gpuMillionPerSecond();
            if (best > r.cpuAggregate()) {
                sb.append(String.format(Locale.ROOT,
                        "           The device is not the limit: at %d positions it reaches %.0f M pos/s,%n"
                                + "           which would win. It is the dispatch size that is too small.%n",
                        r.sweep().get(r.sweep().size() - 1).batch(), best));
            }
        }
        if (r.syntheticGraph()) {
            sb.append("  NOTE: measured on a synthetic density graph with no noise samplers.\n"
                    + "        That is cheaper than real terrain on BOTH sides, so the absolute\n"
                    + "        numbers read high and the ratio is what carries. Run\n"
                    + "        /c2me gpubench on a loaded world for figures from your terrain.\n");
        }
        return sb.toString();
    }

    /** Evaluates one position on the CPU. */
    @FunctionalInterface
    public interface PositionFunction {
        double apply(int x, int y, int z);
    }
}
