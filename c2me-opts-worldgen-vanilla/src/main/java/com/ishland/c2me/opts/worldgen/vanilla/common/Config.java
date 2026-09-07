/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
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

package com.ishland.c2me.opts.worldgen.vanilla.common;

import com.ishland.c2me.base.common.config.ConfigSystem;

public class Config {

    public static final boolean cacheStructureHeightQueries = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.cacheStructureHeightQueries")
            .comment("""
                    Whether to remember terrain-height queries within a generation thread.
                    Structure placement asks for the ground height at the same few positions once
                    per structure set, and answering means walking a density column with aquifers
                    -- measured at 26.6% of worldgen CPU on a heavily modded pack, with 61% of the
                    queries repeating. The result is a pure function of the position, so reusing it
                    cannot change generation.""")
            .getBoolean(true, false);

    public static final boolean cacheAquiferFluidStatus = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.cacheAquiferFluidStatus")
            .comment("""
                    Whether to remember aquifer cell fluid levels within a generation thread.
                    An aquifer cell's fluid status is computed per chunk, but the cells sit on a
                    grid that neighbouring chunks share, so each one is recomputed by every chunk
                    whose aquifer probes reach it -- and computing one evaluates erosion and depth
                    at the cell, which on a datapack with deep continental noise stacks was
                    measured at a third of all worldgen CPU. The status is a pure function of the
                    cell position and the world's random state, so reusing it cannot change
                    generation.""")
            .getBoolean(true, false);

    public static final boolean cachePreliminarySurfaceLevels = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.cachePreliminarySurfaceLevels")
            .comment("""
                    Whether to share preliminary surface levels between chunks.
                    To place an aquifer cell's fluid level, vanilla finds the terrain surface in
                    thirteen columns around the cell by walking the initial density down from the
                    top of the world, and remembers each column only for the chunk being
                    generated. Cells reach three chunks out, so every column is walked again by
                    each of some twenty-five neighbouring chunks. The level is a pure function of
                    the column and the world's random state, so sharing it cannot change
                    generation; chunks that blend against pre-1.18 terrain are excluded.""")
            .getBoolean(true, false);

    public static final boolean optimizeAquifer = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.optimizeAquifer")
            .comment("Whether to enable aquifer optimizations to accelerate overworld worldgen\n" +
                    "(may cause incompatibility with other mods)")
            .incompatibleMod("cavetweaks", "*")
            .getBoolean(true, false);

    public static final boolean useEndBiomeCache = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.useEndBiomeCache")
            .comment("""
                    Whether to enable End Biome Cache to accelerate The End worldgen\s
                    This is no longer included in lithium-fabric\s
                    (may cause incompatibility with other mods)
                    """)
            .incompatibleMod("biolith", "*")
            .getBoolean(true, false);

    /**
     * Whether generation reads go through a remembered chunk and a remembered chunk shape.
     *
     * <p>Default on. Reads dominate the features step, and the vanilla path re-derives the
     * chunk and its build limits on every one of them.
     */
    public static final boolean fastBlockAccess = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.fastBlockAccess")
            .comment("""
                    Whether block reads during generation skip the lookups vanilla repeats on
                    every call: a generation region remembers the chunk it last read from, and
                    a generating chunk remembers its own build limits instead of asking the
                    level. Same blocks, fewer steps to reach them.""")
            .getBoolean(true, false);

    /**
     * Whether Lithostitched's sample_density placement condition keeps its wired function.
     *
     * <p>Default on. The condition rebuilds the function on every test; see the mixin.
     */
    public static final boolean cacheLithostitchedWiring = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.cacheLithostitchedWiring")
            .comment("""
                    Whether Lithostitched's sample_density placement condition wires its density
                    function once per dimension instead of on every placement test. The wired
                    function is the same one each rebuild would produce. Only applies when
                    Lithostitched is installed.""")
            .getBoolean(true, false);

    public static final boolean optimizeStructureWeightSampler = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.optimizeStructureWeightSampler")
            .comment("""
                    Whether to enable StructureWeightSampler optimizations to accelerate world generation
                    """)
            .incompatibleMod("porting_lib", "*")
            .incompatibleMod("twilightforest", "*")
            .getBoolean(true, false);

    /**
     * Whether the count-on-every-layer placement walks a column by sections: a section of
     * only air, or one whose palette holds no empty block and no bedrock, is passed in one
     * step, since a ground transition needs an empty block above a non-empty one. Exact by
     * construction; the answer is vanilla's.
     */
    public static final boolean fastLayerScan = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.fastLayerScan")
            .comment("""
                    Whether the count-on-every-layer placement (cave vegetation, on packs with
                    large caves) walks a column by sections instead of block by block: a
                    section that is all air, or whose palette holds no air, water, lava or
                    bedrock, cannot contain a ground transition and is passed in one step.
                    The positions chosen are vanilla's; -Dc2me.verifyLayerScan=true runs
                    vanilla's walk as well and compares every answer.
                    """)
            .getBoolean(true, false);

    /**
     * Whether the multiface spreader (sculk veins, glow lichen, the sculk patch feature) walks
     * the six directions with loops instead of streams. Same order, same early exit, same
     * random draws; only the stream machinery goes.
     */
    public static final boolean sculkSpreaderLoops = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.sculkSpreaderLoops")
            .comment("""
                    Whether the multiface spreader (sculk veins, glow lichen, the sculk patch
                    feature in the deep dark) walks the six directions with plain loops instead
                    of streams. The order, the early exit and the random draws are vanilla's.
                    """)
            .getBoolean(true, false);

    /**
     * Whether ore blobs are stamped from precomputed shapes instead of built per placement.
     * Off by default: it is the first switch in this mod that changes the world.
     */
    public static final boolean approximateOres = new ConfigSystem.ConfigAccessor()
            .key("approximateFeatures.ores")
            .comment("""
                    Whether ore blobs are stamped from precomputed shapes instead of having
                    their shape built at every placement.
                    THIS CHANGES THE WORLD. Everything about where and how much ore there is
                    stays: the anchor positions, the blob sizes, the shape distribution, which
                    block becomes which ore, and the discard next to open air. What changes is
                    that a blob takes one of 32 precomputed shapes per size rather than a fresh
                    one, so two blobs of a size can be identical, and the test that skips a blob
                    above the terrain is taken at the blob's centre instead of over its whole
                    footprint. Worlds generated with this on and off differ; both are stable and
                    reproducible on their own.
                    Ore placement is about a sixth of the features step on a heavily modded pack.
                    """)
            .getBoolean(false, false);

    /**
     * Whether the stone-patch feature writes through the section when the block going in and
     * the block coming out are bookkept identically. Exact: the same seed gives the same world.
     */
    public static final boolean fastBlobWrites = new ConfigSystem.ConfigAccessor()
            .key("vanillaWorldGenOptimizations.fastBlobWrites")
            .comment("""
                    Whether the stone-patch feature (ReplaceBlobs, used heavily by terrain mods)
                    writes its blocks straight into the chunk sections instead of through the
                    chunk's write path.
                    Only when the two blocks agree on everything a write bookkeeps -- the four
                    heightmaps, light emission and occlusion, fluids, block entities, points of
                    interest and post-processing -- so nothing that would have been updated is
                    skipped. Any other pair is left to vanilla. The world is unchanged.
                    """)
            .getBoolean(true, false);

}
