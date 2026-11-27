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

import com.ishland.c2me.base.common.config.ConfigSystem;

public class Config {

    /**
     * Whether a server that has a GPU it cannot reach is repaired rather than left silent.
     *
     * <p>Default on. The situation it covers is narrow and entirely diagnostic-proof from
     * the outside: a dedicated server ships no LWJGL, so a machine with a perfectly good
     * OpenCL driver logs the same "no usable device" line as a machine with none, and the
     * admin has no way to tell which they have. It only ever acts on a dedicated server, it
     * never restarts anything, and it backs the launch arguments up before touching them.
     */
    public static final boolean autoInstallLwjgl = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuAutoInstallLwjgl")
            .comment("""
                    Whether a dedicated server that has an OpenCL driver but no LWJGL installs
                    the missing LWJGL itself and asks to be restarted.
                    A server ships no LWJGL, because it renders nothing, so the OpenCL binding
                    this mod carries has nothing to bind to: a machine with a working driver
                    reports no usable device, exactly as a machine with no driver does. With
                    this on, that case installs LWJGL into the server's own libraries folder,
                    adds it to the class path in the launch argument file (backed up first as
                    .c2me-backup) and logs a request to restart. It never restarts the server
                    itself, and it never touches a client, which has its own LWJGL already.""")
            .getBoolean(true, false);

    /**
     * Whether a kernel measured slower than the CPU is actually stopped.
     *
     * <p>Default off, deliberately. The measurement below is new and the decision it drives is
     * invisible from inside the game, so the sequence is: watch it be right for a while, then
     * turn it on.
     */
    public static final boolean disableSlowKernels = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuDisableSlowKernels")
            .comment("""
                    Whether to stop using an OpenCL kernel that measures slower than the CPU.

                    Not every density function is worth sending to a GPU. A large one compiles
                    into an enormous kernel, and register pressure can leave it slower than the
                    single worldgen thread that is waiting for it -- at which point the device
                    is costing terrain speed rather than adding it.

                    Each kernel is timed against the same positions computed on the CPU, and a
                    kernel that loses is a candidate to be dropped for the rest of the session.
                    Turning this on acts on that; leaving it off only reports it, if
                    gpuReportSlowKernels is set.
                    """)
            .getBoolean(false, false);

    /**
     * Whether the decision is logged when it is not acted on.
     *
     * <p>Default on. A measurement nobody sees is the same as no measurement, and this is the
     * only way to find out whether the rule would have made the right call before trusting it
     * with the actual switch.
     */
    public static final boolean reportSlowKernels = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuReportSlowKernels")
            .comment("""
                    Whether to log what gpuDisableSlowKernels would have done.

                    Independent of gpuDisableSlowKernels: with that off this reports the verdict
                    and changes nothing, which is how to find out whether the rule is making the
                    right call before letting it act. With both on, the log says what was
                    actually stopped.
                    """)
            .getBoolean(true, false);

    /**
     * Whether the GPU decides every block of the noise step, not only the density corners.
     *
     * <p>Default on, because the corner grids alone leave half the worldgen CPU in the fill
     * loop the grids feed -- most of it the aquifer's nearest-cell search, which runs for every
     * air block above ground.
     */
    public static final boolean fillBlocks = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuFillBlocks")
            .comment("""
                    Whether the GPU also decides every block of the noise step, not only the
                    density corners. With this on, the aquifer, the ore veins, the structure
                    beardifier and the outer density arithmetic run in one kernel per chunk, and
                    the CPU only copies block states out of the result. Measured on a 283-mod
                    pack, 4,225 chunks in single precision: 46.3 s without, 37.7 s with.
                    Verified block for block against the CPU path in parity mode -- 329 million
                    blocks, none differing -- so it is subject to exactly the same divergence as
                    the rest of the GPU path and no more. Needs useGpuAcceleration. Chunks that
                    border pre-1.18 terrain, or that carry a mod's own terrain adaptation, keep
                    the CPU path.""")
            .getBoolean(true, false);


    /**
     * Whether the aquifer's cells are computed on the device rather than uploaded.
     *
     * <p>Default on. The cell table was the last per-chunk input the host still computed for
     * the fill, through a cross-chunk cache of preliminary surface walks, and it is pure
     * density-function work of exactly the kind the device already does for the corners.
     */
    public static final boolean deviceCells = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuAquiferCells")
            .comment("""
                    Whether the aquifer cells a chunk needs -- each cell's random point and
                    the fluid level and type vanilla decides there from the surrounding
                    terrain surface -- are computed on the GPU as part of the block fill,
                    instead of on the CPU and uploaded. Needs gpuFillBlocks. Off, the CPU
                    computes them through its cross-chunk cache as before.""")
            .getBoolean(true, false);

    /**
     * Whether the biome step's climate sampling and biome search run on the device.
     *
     * <p>Default on. The six climate graphs are the same density-function work the fill
     * already does, and the search over the biome list is a few hundred integer distances per
     * quart; both ride along with the chunk decided ahead.
     */
    public static final boolean biomes = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuBiomes")
            .comment("""
                    Whether a chunk's biomes are decided on the GPU: the six climate functions
                    sampled at every quart and the nearest biome of the dimension's list found
                    by testing every entry, in the same quantised integer arithmetic vanilla
                    uses. Only for a plain multi-noise biome source, and only for chunks that
                    neither blend with old terrain nor carry below-zero retrogen. Needs
                    gpuFillBlocks. Disabled by default: modded biome source hooks may need CPU resolution.""")
            .getBoolean(false, false);

    /**
     * Whether the surface step runs on the device.
     *
     * <p>Default on. The dimension's surface rule tree is compiled into the fill program and
     * every column of a chunk walks it on the GPU; the host reads the chunk's blocks as four
     * classes, uploads them with the stored biomes around the chunk, and writes back what
     * changed. Needs the aquifer cells on the device, since the preliminary surface the rules
     * look at is the same walk.
     */
    public static final boolean surface = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuSurface")
            .comment("""
                    Whether a chunk's surface is built on the GPU: the dimension's surface rules
                    compiled to OpenCL and walked for every column, with the same noises, randoms
                    and biome lookups vanilla uses. Chunks in eroded badlands or frozen oceans,
                    whose surfaces have extra steps, stay on the CPU. Needs gpuAquiferCells.
                    Disabled by default for compatibility with modded surface hooks.""")
            .getBoolean(false, false);

    /**
     * Whether structure height queries are answered by the device.
     *
     * <p>Default on. Finding the ground for a structure walks a whole column through the
     * block-state rule; with the cells on the device, the walk is a column of the fill.
     */
    public static final boolean deviceColumns = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuHeightQueries")
            .comment("""
                    Whether the terrain height queries structure placement makes are answered
                    on the GPU, as one column of the block fill, instead of by walking the
                    column on the CPU through the full block-state rule. Needs gpuAquiferCells.
                    Queries are batched across worker threads. Disabled by default for mod compatibility.""")
            .getBoolean(false, false);

    /**
     * Whether a chunk the device decided is written into its sections in one go.
     *
     * <p>Default on. The per-block loop it replaces was 13.6% of all worker CPU with the
     * device deciding every block, all of it bookkeeping around bytes that already existed.
     */
    public static final boolean bulkWrite = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuBulkWrite")
            .comment("""
                    Whether a chunk whose blocks the GPU decided is written into its sections
                    all at once, instead of through vanilla's loop over every block. Each
                    section's palette and bit storage are packed straight from the result and
                    the heightmaps computed from it; the blocks, heightmaps and fluid updates
                    are exactly what the loop produces. Needs gpuFillBlocks.""")
            .getBoolean(true, false);

    /**
     * The percentage of chunks generated entirely on the CPU while the device handles the rest.
     *
     * <p>A worker that hands a chunk to the device then waits for it, so on its own the GPU
     * path is substitutive: it replaces CPU work rather than adding to it, and a core the
     * device frees goes idle unless something else is eligible to run. Reserving a share of
     * chunks for the CPU puts both to work at once.
     *
     * <p>Zero by default, because the right share is a property of the machine -- how many
     * cores against how fast a device -- and because chunk generation is bounded by its
     * dependency pyramid well before it is bounded by cores, so there may be nothing to win.
     */
    public static final int cpuSharePercent = (int) new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.gpuCpuSharePercent")
            .comment("""
                    The percentage of chunks generated entirely on the CPU while the GPU takes
                    the rest, from 0 to 100.
                    A worker that sends a chunk to the device waits for the answer, so the GPU
                    path replaces CPU work rather than adding to it. Setting this above zero
                    keeps a fraction of chunks on the CPU so that both run at once. Which chunks
                    is decided from their position, so a world generates the same way twice.
                    Terrain is unaffected in parity mode. With parity off, the CPU-generated
                    chunks are the ones that match vanilla and the rest do not, so leave this at
                    zero there unless measuring.
                    """)
            .getLong(0L, 0L, ConfigSystem.LongChecks.NON_NEGATIVE_VALUE_ONLY);

    public static void init() {
        // intentionally empty; touching the class is what reads the config
    }

    private Config() {
    }

}
