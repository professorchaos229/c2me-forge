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

package com.ishland.c2me.rewrites.chunksystem.common;

import com.ishland.c2me.base.common.config.ConfigSystem;

public class Config {

    public static final boolean asyncSerialization = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.asyncSerialization")
            .comment("""
                    Whether to enable async serialization
                    """)
            .getBoolean(true, false);

    public static final boolean recoverFromErrors = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.recoverFromErrors")
            .comment("""
                    Whether to recover from errors when loading chunks\s
                     This will cause errored chunk to be regenerated entirely, which may cause data loss\s
                     Only applies when async chunk loading is enabled
                     """)
            .getBoolean(false, false);

    public static final boolean allowPOIUnloading = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.allowPOIUnloading")
            .comment("""
                    Whether to allow POIs (Point of Interest) to be unloaded
                    Unloaded POIs are reloaded on-demand or when the corresponding chunks are loaded again,
                    which should not cause any behavior change
                    \s
                    Note:
                    Vanilla never unloads POIs when chunks unload, causing small memory leaks
                    These leaks adds up and eventually cause issues after generating millions of chunks
                    in a single world instance
                    """)
            .getBoolean(true, false);

    public static final boolean suppressGhostMushrooms = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.suppressGhostMushrooms")
            .comment("""
                    This option workarounds MC-276863, a bug that makes mushrooms appear in non-postprocessed chunks
                    This bug is amplified with notickvd as it exposes non-postprocessed chunks to players
                    
                    This should not affect other worldgen behavior and game mechanics in general
                    """)
            .incompatibleMod("twilightforest", "*")
            .getBoolean(true, false);

    public static final boolean syncPlayerTickets = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.syncPlayerTickets")
            .comment("""
                    Whether to synchronize the management of player tickets
                    
                    In vanilla Minecraft, player tickets are not always removed immediately when players leave an area.
                    The delay in removal increases with the chunk system’s throughput, but due to vanilla’s typically
                    slow chunk loading, tickets are almost always removed immediately. However, some contraptions rely
                    on this immediate removal behavior and tend to be broken with the increased chunk throughput.
                    Enabling this option synchronizes player ticket handling, making it more predictable and
                    thus improving compatibility with these contraptions.
                    """)
            .getBoolean(true, false);

    public static final boolean fluidPostProcessingToScheduledTick = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.fluidPostProcessingToScheduledTick")
            .comment("""
                    Whether to turn fluid postprocessing into scheduled tick
                    
                    Fluid post-processing is very expensive when loading in new chunks, and this can affect
                    MSPT significantly. This option delays fluid post-processing to scheduled tick to hopefully
                    mitigate this issue.
                    """)
            .getBoolean(true, false);

    public static final boolean filterFluidPostProcessing = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.filterFluidPostProcessing")
            .comment("""
                    Whether to filter fluid post-processing on worldgen threads
                    
                    The worldgen processes creates a lot of unnecessary fluid post-processing tasks,
                    which can overload the server thread and cause stutters.
                    This applies a rough filter to filter out fluids that are definitely not going to flow
                    """)
            .getBoolean(true, false);

    public static final boolean useLegacyScheduling = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.useLegacyScheduling")
            .comment("""
                    Whether to use legacy scheduling for neighbor chunks
                    
                    Enabling this restores the behavior of always loading in neighbor chunks when a chunk is loaded.
                    
                    This is currently deprecated and will be removed in the future.
                    """)
            .getBoolean(false, false);

    public static final boolean lowMemoryMode = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.lowMemoryMode")
            .comment("""
                    Whether to enable low memory mode
                    
                    This option will attempt to aggressively unload unused chunks.
                    Only applies when useLegacyScheduling is disabled.
                    """)
            .getBoolean(false, false);

    public static final boolean delayFullChunkEvents = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.delayFullChunkEvents")
            .comment("""
                    Whether to delay full chunk events to after full chunk future have been completed
                    This restores the buggy behavior in NeoForge that the ecosystem have been relying on
                    
                    Enabling this will almost certainly break vanilla behavior, disabled by default on fabric
                    Do not change this unless you know what you are doing
                    """)
            .getBoolean(false, false);

    /**
     * Whether steps that write into their neighbours lock a tile of the world instead of a
     * square of chunks around themselves.
     *
     * <p>Only the features step writes outside its own chunk -- radius 1, so a 3x3 square -- and
     * that lock is where 30% of all lock attempts are refused. On a fixed grid, the same
     * exclusion can be expressed as "the tiles this step's writes reach into", which is one to
     * four tokens rather than nine, and never a token another step is using for a chunk.
     *
     * <p>It is strictly more conservative than the per-chunk lock and so cannot introduce a
     * race: two tasks whose write areas overlap share a chunk, that chunk is in exactly one
     * tile, and both tasks lock it. The cost is the other side of the same coin -- two chunks
     * far enough apart to be safe today will still exclude each other if they land in one tile.
     */
    public static final boolean tileLocking = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.tileLocking")
            .comment("""
                    Whether world generation locks tiles of a fixed grid instead of a square of
                    chunks around each chunk being generated.
                    Only affects the features step, the one step that writes blocks outside its
                    own chunk. Tile locking takes one to four locks instead of nine, but makes
                    every chunk in a tile exclude every other, where today two chunks three apart
                    can run at once. Which of those wins depends on the tile size and on how wide
                    the generation front is.
                    Safe either way: a tile lock forbids everything the chunk lock forbids and
                    more.

                    Off by default because it was measured and it loses, badly and for a visible
                    reason. On a 283-mod pack, 4,225 chunks: 40.4 s with this off, 51.9 s at a
                    tile of 4, 101.5 s at a tile of 16. Lock refusals go the wrong way -- 30.2%,
                    then 44.4%, then 75.6% -- and workers running fall from 10.3 to 7.9 to 3.8,
                    because every chunk in a tile now excludes every other where before only
                    chunks within two of each other did. Tiles make the lock coarser, not looser.
                    The switch is kept so the result stays reproducible rather than folklore.
                    """)
            .getBoolean(false, false);

    /**
     * Edge of the tile grid, in chunks. Powers of two only, so a chunk's tile is a shift.
     */
    public static final int tileSize = (int) new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.tileSize")
            .comment("""
                    Edge of the world-generation tile grid, in chunks, when tileLocking is on.
                    Rounded down to a power of two between 4 and 128. Small tiles behave like the
                    per-chunk lock with less bookkeeping; large tiles serialise more chunks
                    against each other but leave fewer, larger independent units.
                    """)
            .getLong(16L, 16L, ConfigSystem.LongChecks.POSITIVE_VALUES_ONLY);

    /**
     * How far around itself the features step locks. 1 is vanilla's write radius -- the 3x3
     * square its features may write into -- and the only radius under which a chunk is written
     * by one thread at a time by construction. 0 locks the chunk alone and lets the features of
     * neighbouring chunks run at once; the block storage is then serialised per section and a
     * chunk's heightmaps, post-processing lists, block entities and ticks per chunk, and the
     * initialize-light step waits for the neighbours' features so that nothing writes into a
     * chunk while its light sources are read off it. See {@code docs/scheduler-ceiling.md}.
     */
    public static final long featuresLockRadius = new ConfigSystem.ConfigAccessor()
            .key("chunkSystem.featuresLockRadius")
            .comment("""
                    How far around itself the features step locks while it runs, in chunks.
                    1 (default) is vanilla's write radius: the 3x3 square of chunks a chunk's
                    features may write into, and one thread at a time in each.
                    0 locks only the chunk itself, so the features of neighbouring chunks run at
                    the same time. Every write into a chunk is then serialised (per section for
                    the blocks, per chunk for heightmaps, post-processing, block entities and
                    ticks), and a chunk's light is initialised only once all its neighbours'
                    features are done. What changes is the order in which two neighbours' features
                    reach the blocks near their shared border, which vanilla does not fix either;
                    a tree from one chunk and a patch from the next may now interleave rather than
                    follow each other, and a feature may read a neighbour's block that the
                    neighbour's own features are about to change. Run-to-run terrain already
                    differs at chunk borders for the same reason.
                    Measured on a 283-mod pack: the lock is on the critical path of a pregeneration
                    (radius 2 costs 25% of wall time against radius 1).
                    2 over-locks, safe and slow, kept for that measurement.
                    """)
            .getLong(1L, 1L);

    /** {@link #tileSize} as a shift, clamped to the documented range. */
    public static final int tileShift =
            Integer.numberOfTrailingZeros(Integer.highestOneBit(
                    Math.max(4, Math.min(128, tileSize))));

    public static void init() {
        // intentionally empty
    }

}
