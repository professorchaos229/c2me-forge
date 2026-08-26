package com.ishland.c2me.opts.accel.gpu;

import com.ishland.c2me.base.common.GlobalExecutors;
import com.ishland.c2me.opts.accel.gpu.runtime.CLDevices;
import com.ishland.c2me.opts.accel.gpu.runtime.GeneratedKernelCheck;
import com.ishland.c2me.opts.accel.gpu.runtime.GpuAdvisor;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.common.Mod;

@Mod("c2me_opts_accel_gpu")
public class C2MEOptsAccelGpuMod {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("C2ME GPU");

    public C2MEOptsAccelGpuMod() {
        MinecraftForge.EVENT_BUS.addListener(C2MEOptsAccelGpuMod::registerCommands);
    }

    /**
     * Registers {@code /c2me gpubench}.
     *
     * <p>Registered from this module rather than from c2me-server-utils, which owns the rest of
     * the /c2me tree, so that the command exists exactly when the GPU module does and neither
     * module has to depend on the other.
     *
     * <p>The same benchmark runs without a server through {@code GpuBenchmarkMain} -- an admin
     * deciding whether to commit a world to GPU acceleration should not have to start one first.
     */
    private static void registerCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(
                LiteralArgumentBuilder.<CommandSourceStack>literal("c2me")
                        .then(Commands.literal("gpubench")
                                .requires(source -> source.hasPermission(2))
                                .executes(context -> {
                                    run(context.getSource());
                                    return 1;
                                })));
    }

    private static void run(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal(
                "Running the GPU benchmark; this takes a few seconds."), false);
        // Off the server thread: the sweep blocks on the device for on the order of a second,
        // and stalling the tick loop to answer a question about throughput would be its own joke.
        Thread thread = new Thread(() -> {
            String report;
            try {
                CLDevices.DeviceInfo device = CLDevices.select();
                if (device == null) {
                    report = "C2ME GPU benchmark\n  no usable OpenCL device found.\n"
                            + "  VERDICT: leave GPU acceleration OFF.\n";
                } else {
                    report = GpuAdvisor.report(GpuAdvisor.measure(
                            device,
                            GeneratedKernelCheck.buildGraph(),
                            GeneratedKernelCheck::evaluate,
                            GlobalExecutors.GLOBAL_EXECUTOR_PARALLELISM,
                            GpuAdvisor.CHUNK_GRID_POSITIONS,
                            true));
                }
            } catch (Throwable t) {
                report = "C2ME GPU benchmark failed: " + t + "\n"
                        + "  VERDICT: leave GPU acceleration OFF.\n";
            }
            String finalReport = report;
            // Also to the log, always. A command run over RCON returns before this thread
            // finishes, so the caller sees "running the benchmark" and never the answer; the
            // log is the one place both an RCON admin and a console admin can read it.
            for (String line : finalReport.split("\n")) {
                LOGGER.info(line);
            }
            source.getServer().execute(() -> {
                for (String line : finalReport.split("\n")) {
                    source.sendSuccess(() -> Component.literal(line), false);
                }
            });
        }, "C2ME GPU benchmark");
        thread.setDaemon(true);
        thread.start();
    }
}
