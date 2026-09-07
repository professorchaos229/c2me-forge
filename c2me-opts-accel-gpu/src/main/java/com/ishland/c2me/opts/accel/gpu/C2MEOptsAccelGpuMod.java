package com.ishland.c2me.opts.accel.gpu;

import com.ishland.c2me.base.common.GlobalExecutors;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ast.McToAst;
import com.ishland.c2me.opts.dfc.common.ast.AstTransformer;
import com.ishland.c2me.opts.dfc.common.ast.misc.CacheLikeNode;
import com.ishland.c2me.opts.dfc.common.ast.opto.OptoPasses;
import com.ishland.c2me.opts.dfc.common.gen.jvm.AbstractCompiledDensityFunction;
import com.ishland.c2me.opts.accel.gpu.runtime.CLDevices;
import com.ishland.c2me.opts.accel.gpu.runtime.GeneratedKernelCheck;
import com.ishland.c2me.opts.accel.gpu.runtime.GpuAdvisor;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.common.Mod;

@Mod("c2me_opts_accel_gpu")
public class C2MEOptsAccelGpuMod {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("C2ME GPU");

    public C2MEOptsAccelGpuMod() {
        // Height maps are computed ahead of the structure step that asks for them; the chunk
        // system says when the step is queued, and this module listens.
        if (ModuleEntryPoint.enabled) {
            com.ishland.c2me.base.common.GenerationHooks.structureStartsScheduled =
                    com.ishland.c2me.opts.accel.gpu.common.GpuColumns::prefetch;
            // Before anything asks for a device: a dedicated server with an OpenCL driver
            // and no LWJGL cannot reach its GPU, and cannot say so either -- the failure
            // looks exactly like having no driver. This is the one chance to notice.
            com.ishland.c2me.opts.accel.gpu.common.LwjglBootstrap.check();
        }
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

    /** Replaces every cache marker with the graph underneath it. See findWorldGraph. */
    private static final AstTransformer CACHE_STRIPPER = node ->
            node instanceof CacheLikeNode cacheLike ? cacheLike.getDelegate() : node;

    /** The overworld's final density function, as an AST and as something the CPU can run. */
    private record WorldGraph(AstNode graph, GpuAdvisor.PositionFunction cpu) {
    }

    /**
     * Builds the benchmark's workload from the loaded world.
     *
     * <p>Both sides have to evaluate the same thing or the ratio means nothing, so the CPU
     * reference is vanilla's own {@link DensityFunction} and the GPU side is that same function
     * put through the density-function compiler's AST. Falls back to the synthetic graph -- and
     * says so in the report -- rather than guessing, if the dimension is not noise-based or the
     * function cannot be converted.
     */
    private static WorldGraph findWorldGraph(CommandSourceStack source) {
        try {
            ServerLevel level = source.getLevel();
            if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator)) {
                LOGGER.info("This dimension is not noise-based; benchmarking the synthetic graph.");
                return null;
            }
            RandomState randomState = level.getChunkSource().randomState();
            DensityFunction density = randomState.router().finalDensity();

            // Unwrap the density function compiler's own output first. The router this reads has
            // already been compiled by c2me-opts-dfc, and putting a CompiledDensityFunction back
            // through McToAst yields an opaque DelegateNode that no OpenCL emitter handles -- the
            // benchmark then reports "the device could not run the benchmark kernel", which says
            // nothing about the device. The fallback it carries is the original vanilla function,
            // noise samplers bound, which is what the AST is supposed to be built from.
            while (density instanceof AbstractCompiledDensityFunction compiled) {
                DensityFunction fallback = compiled.getFallback();
                if (fallback == null || fallback == density) break;
                density = fallback;
            }

            final DensityFunction vanillaDensity = density;
            AstNode ast = McToAst.toAst(vanillaDensity);
            if (ast == null) return null;

            // Drop every cache marker, not just the one on top. finalDensity() is wrapped in an
            // "Interpolated" marker and carries more of them further down, and there is no OpenCL
            // emitter for any of them -- in production the GPU never runs a marker, it runs the
            // delegate underneath one, an interpolator at a time (see InterpolatorGrids).
            //
            // Stripping them all is what the device would evaluate anyway: a cache is a CPU idea,
            // and the kernel computes every position it is handed. The DFC's own OpenCL pass does
            // the same to caches nested inside a flat cache.
            ast = ast.transform(CACHE_STRIPPER);
            // Same optimisation pass the real path uses, so the generated kernel matches.
            ast = OptoPasses.optimizeOCL(ast).optimized();

            // A single-position context: the benchmark asks for one coordinate at a time on the
            // CPU side, which is what the GPU's per-position throughput is being compared against.
            GpuAdvisor.PositionFunction cpu = (x, y, z) ->
                    vanillaDensity.compute(new DensityFunction.SinglePointContext(x, y, z));
            LOGGER.info("Benchmarking this world's density graph from {}.",
                    level.dimension().location());
            return new WorldGraph(ast, cpu);
        } catch (Throwable t) {
            LOGGER.info("Could not read this world's density graph ({}); "
                    + "benchmarking the synthetic one.", t.toString());
            return null;
        }
    }

    private static void run(CommandSourceStack source) {
        // The module's mixins are gated on its config flag, and the noise accessors this needs are
        // among them -- with the flag off they are simply not applied and the benchmark dies on a
        // ClassCastException that says nothing useful. The command itself is registered from the
        // mod constructor, so it runs either way; saying so beats failing obscurely.
        if (!ModuleEntryPoint.enabled) {
            source.sendSuccess(() -> Component.literal(
                    "GPU acceleration is disabled, so this module's mixins are not applied and "
                            + "the benchmark cannot read the world's noise samplers. Set "
                            + "vanillaWorldGenOptimizations.useGpuAcceleration = true and restart "
                            + "to measure; it stays off until you decide from the numbers."), false);
            return;
        }
        source.sendSuccess(() -> Component.literal(
                "Running the GPU benchmark. Compiling a modded density graph can take a very long "
                        + "time -- 50 minutes and counting has been observed on this pack -- and "
                        + "the result is cached per graph and driver."), false);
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
                    // The world's own density graph when there is one, which is the entire point
                    // of running this from a server rather than from GpuBenchmarkMain. The
                    // synthetic graph has no noise samplers in it, so it is far cheaper than real
                    // terrain on BOTH sides and the CPU baseline in particular reads several
                    // times too fast -- a verdict computed from it is not about this world.
                    WorldGraph world = findWorldGraph(source);
                    report = GpuAdvisor.report(GpuAdvisor.measure(
                            device,
                            world != null ? world.graph() : GeneratedKernelCheck.buildGraph(),
                            world != null ? world.cpu() : GeneratedKernelCheck::evaluate,
                            GlobalExecutors.GLOBAL_EXECUTOR_PARALLELISM,
                            GpuAdvisor.CHUNK_GRID_POSITIONS,
                            world == null));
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
