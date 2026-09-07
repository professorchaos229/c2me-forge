package com.ishland.c2me.opts.accel.gpu.runtime;

/**
 * Runs the GPU benchmark without a server.
 *
 * <p>For a server admin deciding whether to switch GPU acceleration on before committing a world
 * to it, and for development, where booting Minecraft to answer a throughput question is a poor
 * trade. It picks a device the same way the mod does, so "no usable device" here means the same
 * thing it would mean in game.
 *
 * <p>The graph is synthetic and has no noise samplers, so it is cheaper than a real world's and
 * the numbers read high. The report says so. For a figure that reflects actual terrain, run
 * {@code /c2me gpubench} on a loaded world.
 */
public final class GpuBenchmarkMain {

    public static void main(String[] args) {
        CLDevices.DeviceInfo device = CLDevices.select();
        if (device == null) {
            System.out.println("C2ME GPU benchmark");
            System.out.println("  no usable OpenCL device found.");
            System.out.println("  VERDICT: leave GPU acceleration OFF.");
            System.exit(0);
        }
        int workers = Runtime.getRuntime().availableProcessors();
        GpuAdvisor.Result result = GpuAdvisor.measure(
                device,
                GeneratedKernelCheck.buildGraph(),
                GeneratedKernelCheck::evaluate,
                workers,
                GpuAdvisor.CHUNK_GRID_POSITIONS,
                true);
        System.out.print(GpuAdvisor.report(result));
    }
}
