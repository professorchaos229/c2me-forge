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

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import com.ishland.c2me.opts.accel.gpu.gen.CLSurfaceRules;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IBiomeManagerAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IBiomeNoiseAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IPerlinSimplexNoiseAccess;
import com.ishland.c2me.opts.accel.gpu.runtime.CLFillProgram;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.synth.PerlinSimplexNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import net.minecraft.util.Mth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The surface step, decided on the device and written back in bulk.
 *
 * <p>The host's part is small: read the chunk's blocks as the four classes the walk cares
 * about, gather the stored biomes of the chunk and its neighbours' bordering quarts, hand
 * both to the program, and write what came back. A chunk the device flags -- a column in a
 * biome with an extension the kernel does not carry -- is left to vanilla untouched.
 *
 * <p>Writing is where the CPU time of the vanilla step mostly went: every block placed goes
 * through the chunk's block setter with its heightmap updates, and the deepslate gradient
 * alone places sixty-odd blocks in every column. Here a section with few changes takes them
 * one by one without locking, a section with many is repacked and read in whole, and the two
 * heightmaps the step maintains are primed once at the end.
 */
public final class GpuSurface {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Run vanilla as well and compare every block; the log carries the first differences. */
    public static final boolean VERIFY = Boolean.getBoolean("c2me.gpu.verifySurface");
    /**
     * After writing, read the chunk back and compare it with what was meant to be written,
     * heightmaps included: a check of the writer rather than of the kernel.
     */
    public static final boolean VERIFY_WRITE = Boolean.getBoolean("c2me.gpu.verifyWrite");
    private static final AtomicLong writeCompared = new AtomicLong();
    private static final AtomicLong writeMismatches = new AtomicLong();
    private static final AtomicLong heightMismatches = new AtomicLong();

    /** Changes per section above which the section is repacked rather than set block by block. */
    private static final int PATCH_THRESHOLD = 96;
    private static final int UNCHANGED = 0xFF;
    private static final int GRID_SIDE = 6;

    private static final AtomicLong chunks = new AtomicLong();
    private static final AtomicLong declined = new AtomicLong();
    private static final AtomicLong extensions = new AtomicLong();
    private static final AtomicLong blocksSet = new AtomicLong();
    private static final AtomicLong sectionsRepacked = new AtomicLong();
    private static final AtomicLong verified = new AtomicLong();
    private static final AtomicLong mismatches = new AtomicLong();
    private static final AtomicLong reported = new AtomicLong();
    /** Where a chunk's time goes on the host: reading, gathering biomes, the dispatch, writing. */
    private static final AtomicLong readNanos = new AtomicLong();
    private static final AtomicLong gridNanos = new AtomicLong();
    private static final AtomicLong dispatchNanos = new AtomicLong();
    private static final AtomicLong applyNanos = new AtomicLong();
    private static final AtomicLong dispatched = new AtomicLong();
    private static final AtomicLong aheadQueued = new AtomicLong();
    private static final AtomicLong aheadDispatches = new AtomicLong();
    private static final AtomicLong aheadDecided = new AtomicLong();
    private static final AtomicLong aheadTaken = new AtomicLong();
    private static final AtomicLong aheadRejected = new AtomicLong();
    private static final AtomicLong aheadLate = new AtomicLong();
    private static final AtomicLong aheadUnavailable = new AtomicLong();
    private static final AtomicLong aheadNanos = new AtomicLong();
    /** Nanoseconds between a job's creation and its step, summed over the jobs taken or late. */
    private static final AtomicLong slackNanos = new AtomicLong();
    private static final AtomicLong slackCount = new AtomicLong();
    private static final AtomicLong slackUnder20ms = new AtomicLong();
    private static final AtomicLong lateWaiting = new AtomicLong();
    private static final AtomicLong latePending = new AtomicLong();

    private GpuSurface() {
    }

    // ---------------------------------------------------------------------------------------
    // the per-dimension tables

    /** The biome list the kernel indexes, and its per-program upload. */
    private record Tables(IdentityHashMap<Holder<Biome>, Integer> index, int count) {
    }

    private static final Map<CLFillProgram, Tables> TABLES = new ConcurrentHashMap<>();
    private static final Set<CLFillProgram> FAILED = ConcurrentHashMap.newKeySet();

    private static Tables tablesFor(CLFillProgram program, CLSurfaceRules.Spec spec, WorldGenRegion region) {
        Tables tables = TABLES.get(program);
        if (tables != null) return tables;
        if (FAILED.contains(program)) return null;
        synchronized (TABLES) {
            tables = TABLES.get(program);
            if (tables != null) return tables;
            if (FAILED.contains(program)) return null;
            try {
                tables = buildTables(program, spec, region);
                TABLES.put(program, tables);
                LOGGER.info("Surface tables uploaded to the GPU: {} biomes, {} biome sets, {} states",
                        tables.count, spec.sets(), spec.palette().size());
                return tables;
            } catch (Throwable t) {
                LOGGER.warn("Surface tables could not be built; the surface step stays on the CPU", t);
                FAILED.add(program);
                return null;
            }
        }
    }

    private static Tables buildTables(CLFillProgram program, CLSurfaceRules.Spec spec, WorldGenRegion region) {
        Registry<Biome> registry = region.registryAccess().registryOrThrow(Registries.BIOME);
        // The three biomes the kernel checks for by index come first, present or not.
        List<Holder<Biome>> list = new ArrayList<>();
        list.add(registry.getHolder(Biomes.ERODED_BADLANDS).orElse(null));
        list.add(registry.getHolder(Biomes.FROZEN_OCEAN).orElse(null));
        list.add(registry.getHolder(Biomes.DEEP_FROZEN_OCEAN).orElse(null));
        IdentityHashMap<Holder<Biome>, Integer> index = new IdentityHashMap<>();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) != null) index.put(list.get(i), i);
        }
        for (Holder.Reference<Biome> holder : registry.holders().toList()) {
            if (index.containsKey(holder)) continue;
            index.put(holder, list.size());
            list.add(holder);
        }
        int count = list.size();
        byte[] sets = new byte[Math.max(1, spec.sets() * count)];
        for (int s = 0; s < spec.sets(); s++) {
            List<ResourceKey<Biome>> keys = spec.biomeSets().get(s);
            for (int b = 0; b < count; b++) {
                Holder<Biome> holder = list.get(b);
                if (holder == null) continue;
                for (ResourceKey<Biome> key : keys) {
                    if (holder.is(key)) {
                        sets[s * count + b] = 1;
                        break;
                    }
                }
            }
        }
        float[] temps = new float[count];
        byte[] mods = new byte[count];
        for (int b = 0; b < count; b++) {
            Holder<Biome> holder = list.get(b);
            if (holder == null) continue;
            Biome biome = holder.value();
            temps[b] = biome.getBaseTemperature();
            mods[b] = (byte) (biome.getModifiedClimateSettings().temperatureModifier()
                    == Biome.TemperatureModifier.FROZEN ? 1 : 0);
        }
        PerlinSimplexNoise[] three = {
                IBiomeNoiseAccess.c2me$temperatureNoise(),
                IBiomeNoiseAccess.c2me$frozenTemperatureNoise(),
                Biome.BIOME_INFO_NOISE
        };
        double[] desc = new double[three.length * 4];
        List<int[]> perms = new ArrayList<>();
        for (int n = 0; n < three.length; n++) {
            IPerlinSimplexNoiseAccess access = (IPerlinSimplexNoiseAccess) three[n];
            SimplexNoise[] levels = access.c2me$noiseLevels();
            for (SimplexNoise level : levels) {
                if (level == null) throw new IllegalStateException("a temperature noise has an empty octave");
                int[] p = ((INoiseInternals.SimplexNoiseAccess) level).c2me$simplexP();
                if (p.length != 512) throw new IllegalStateException("simplex permutation of " + p.length);
                perms.add(p);
            }
            desc[n * 4] = perms.size() - levels.length;
            desc[n * 4 + 1] = levels.length;
            desc[n * 4 + 2] = access.c2me$highestFreqInputFactor();
            desc[n * 4 + 3] = access.c2me$highestFreqValueFactor();
        }
        int[] table = new int[perms.size() * 512];
        for (int i = 0; i < perms.size(); i++) System.arraycopy(perms.get(i), 0, table, i * 512, 512);
        long[] seeds = spec.seeds().clone();
        seeds[0] = ((IBiomeManagerAccess) region.getBiomeManager()).c2me$biomeZoomSeed();
        program.setSurfaceTables(seeds, sets, temps, mods, table, desc, spec.bands(), count);
        return new Tables(index, count);
    }

    // ---------------------------------------------------------------------------------------
    // the chunk

    /** One section's states as read: the palette and the id of every block, or null for air. */
    private static final class Section {
        /** Null for a global palette, where the ids are registry ids. */
        final BlockState[] palette;
        /** Null when the section holds a single state. */
        final int[] ids;

        Section(BlockState[] palette, int[] ids) {
            this.palette = palette;
            this.ids = ids;
        }

        BlockState state(int index) {
            if (this.ids == null) return this.palette[0];
            int id = this.ids[index];
            return this.palette != null ? this.palette[id] : Block.BLOCK_STATE_REGISTRY.byId(id);
        }
    }

    private record Extracted(byte[] codes, Section[] sections, int minY, int height) {
        BlockState original(int lx, int lz, int iy) {
            Section section = this.sections[iy >> 4];
            if (section == null) return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            return section.state(((iy & 15) << 8) | (lz << 4) | lx);
        }
    }

    private static final int CLASS_AIR = 0;
    private static final int CLASS_DEFAULT = 1;
    private static final int CLASS_FLUID = 2;
    private static final int CLASS_OTHER = 3;
    private static final int CLASS_WATER = 4;

    private static byte classify(BlockState state, BlockState defaultBlock) {
        if (state.isAir()) return CLASS_AIR;
        if (state == defaultBlock) return CLASS_DEFAULT;
        if (state.is(net.minecraft.world.level.block.Blocks.WATER)) return CLASS_WATER;
        if (!state.getFluidState().isEmpty()) return CLASS_FLUID;
        return CLASS_OTHER;
    }

    /**
     * Reads the chunk's blocks through each section's serialised form: the palette and the
     * packed ids, unpacked here, rather than four thousand palette lookups per section.
     */
    private static Extracted extract(ChunkAccess chunk, BlockState defaultBlock, int minY, int height) {
        int sectionCount = height >> 4;
        byte[] codes = new byte[256 * height];
        Section[] sections = new Section[sectionCount];
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(8192));
        for (int s = 0; s < sectionCount; s++) {
            LevelChunkSection section = chunk.getSection(s);
            if (section.hasOnlyAir()) continue;
            buf.clear();
            section.getStates().write(buf);
            int bits = buf.readByte();
            BlockState[] palette = null;
            if (bits == 0) {
                palette = new BlockState[]{Block.BLOCK_STATE_REGISTRY.byId(buf.readVarInt())};
            } else if (bits <= 8) {
                int n = buf.readVarInt();
                palette = new BlockState[n];
                for (int i = 0; i < n; i++) palette[i] = Block.BLOCK_STATE_REGISTRY.byId(buf.readVarInt());
            }
            int longs = buf.readVarInt();
            int[] ids = null;
            if (bits > 0) {
                ids = new int[4096];
                int perLong = 64 / bits;
                long mask = (1L << bits) - 1L;
                int i = 0;
                for (int w = 0; w < longs && i < 4096; w++) {
                    long word = buf.readLong();
                    for (int j = 0; j < perLong && i < 4096; j++, i++) {
                        ids[i] = (int) ((word >>> (j * bits)) & mask);
                    }
                }
            }
            byte[] classes = null;
            if (palette != null) {
                classes = new byte[palette.length];
                for (int i = 0; i < palette.length; i++) classes[i] = classify(palette[i], defaultBlock);
            }
            Section data = new Section(palette, ids);
            sections[s] = data;
            int base = (s << 4);
            for (int y = 0; y < 16; y++) {
                int iy = base + y;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int at = (y << 8) | (z << 4) | x;
                        byte cls;
                        if (classes != null) {
                            cls = classes[ids == null ? 0 : ids[at]];
                        } else {
                            cls = classify(Block.BLOCK_STATE_REGISTRY.byId(ids[at]), defaultBlock);
                        }
                        codes[(x * 16 + z) * height + iy] = cls;
                    }
                }
            }
        }
        return new Extracted(codes, sections, minY, height);
    }

    /**
     * The stored biomes of the six-by-six quart columns around and including the chunk, as
     * the biome manager's zoom reads them: this chunk's from the chunk, the border's from the
     * neighbours, which the region holds at biome status or better.
     *
     * @return null if a biome is not in the table, which sends the chunk to vanilla
     */
    private static int[] grid(WorldGenRegion region, ChunkAccess chunk, Tables tables, int minY, int rows) {
        int[] grid = new int[GRID_SIDE * GRID_SIDE * rows];
        int chunkX = chunk.getPos().x;
        int chunkZ = chunk.getPos().z;
        int minQuartY = minY >> 2;
        for (int gx = 0; gx < GRID_SIDE; gx++) {
            int qx = (chunkX << 2) - 1 + gx;
            int cx = qx >> 2;
            for (int gz = 0; gz < GRID_SIDE; gz++) {
                int qz = (chunkZ << 2) - 1 + gz;
                int cz = qz >> 2;
                ChunkAccess source = cx == chunkX && cz == chunkZ ? chunk : region.getChunk(cx, cz);
                int at = (gx * GRID_SIDE + gz) * rows;
                for (int row = 0; row < rows; row++) {
                    Holder<Biome> holder = source.getNoiseBiome(qx, minQuartY + row, qz);
                    Integer index = tables.index.get(holder);
                    if (index == null) return null;
                    grid[at + row] = index;
                }
            }
        }
        return grid;
    }

    // ---------------------------------------------------------------------------------------
    // the step

    /** What the verification pass compares once vanilla has run. */
    private record Pending(Extracted before, byte[] out, int[] ranges, BlockState[] palette) {
    }

    private static final ThreadLocal<Pending> PENDING = new ThreadLocal<>();

    /**
     * Builds the chunk's surface on the device.
     *
     * @return true when the chunk is done and vanilla must not run; false when vanilla should
     *         run, which under verification is always, with the device's answer kept for
     *         comparison afterwards
     */
    public static boolean build(WorldGenRegion region, RandomState randomState, ChunkAccess chunk,
                                NoiseGeneratorSettings settings) {
        if (chunk.getBelowZeroRetrogen() != null || Blender.of(region) != Blender.empty()) {
            return decline();
        }
        if (settings.useLegacyRandomSource()) return decline();
        CLFillProgram program = GpuFill.programFor(randomState);
        CLSurfaceRules.Spec spec = GpuFill.surfaceFor(randomState);
        if (program == null || spec == null || !program.hasSurface()) return decline();
        int minY = chunk.getMinBuildHeight();
        int height = chunk.getHeight();
        if (minY != spec.minY() || height != spec.height()) return decline();
        int minGenY = Math.max(minY, settings.noiseSettings().minY());
        int genDepth = Math.min(height, settings.noiseSettings().height());
        if (minGenY != spec.minGenY() || genDepth != spec.genDepth()) return decline();
        Tables tables = tablesFor(program, spec, region);
        if (tables == null) return decline();

        long t0 = System.nanoTime();
        Extracted before = extract(chunk, spec.defaultBlock(), minY, height);
        long t1 = System.nanoTime();
        readNanos.addAndGet(t1 - t0);
        int[] grid = grid(region, chunk, tables, minY, spec.rows());
        long t2 = System.nanoTime();
        gridNanos.addAndGet(t2 - t1);
        if (grid == null) return decline();
        int[] params = new int[CLFillProgram.PARAMS];
        params[0] = chunk.getPos().getMinBlockX();
        params[1] = chunk.getPos().getMinBlockZ();
        byte[] out;
        int[] ranges;
        int flags = 0;
        Job job = AHEAD ? takeJob(program, chunk.getPos().x, chunk.getPos().z) : null;
        if (job != null) {
            long slack = System.nanoTime() - job.created;
            slackNanos.addAndGet(slack);
            slackCount.incrementAndGet();
            if (slack < 20_000_000L) slackUnder20ms.incrementAndGet();
            if (job.state == JOB_WAITING) lateWaiting.incrementAndGet();
            else if (job.state == JOB_PENDING) latePending.incrementAndGet();
        }
        if (job != null && job.state == JOB_DECIDED
                && job.codesHash == hash(before.codes, 0, before.codes.length) && job.gridHash == hash(grid)) {
            // Decided ahead from these very blocks and biomes: what the dispatch below would
            // return, without the dispatch.
            out = job.out;
            ranges = job.ranges;
            aheadTaken.incrementAndGet();
        } else {
            if (job != null) {
                if (job.state == JOB_DECIDED) aheadRejected.incrementAndGet();
                else aheadLate.incrementAndGet();
                job.state = JOB_ABANDONED;
            }
            out = new byte[256 * height];
            ranges = new int[512];
            try {
                flags = program.evaluateSurface(params, before.codes, grid, out, ranges);
            } catch (Throwable t) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("GPU surface failed; this chunk's surface comes from the CPU", t);
                }
                return decline();
            }
            dispatched.incrementAndGet();
            dispatchNanos.addAndGet(System.nanoTime() - t2);
        }
        long t3 = System.nanoTime();
        if (flags != 0) {
            extensions.incrementAndGet();
            return false;
        }
        BlockState[] palette = spec.palette().toArray(new BlockState[0]);
        if (VERIFY) {
            PENDING.set(new Pending(before, out, ranges, palette));
            return false;
        }
        apply(chunk, before, out, ranges, palette);
        applyNanos.addAndGet(System.nanoTime() - t3);
        chunks.incrementAndGet();
        if (VERIFY_WRITE) verifyWrite(chunk, before, out, palette, spec.defaultBlock());
        return true;
    }

    /** Reads the chunk back and compares it with the intended result, block by block. */
    private static void verifyWrite(ChunkAccess chunk, Extracted before, byte[] out, BlockState[] palette,
                                    BlockState defaultBlock) {
        int height = before.height;
        Extracted after = extract(chunk, defaultBlock, before.minY, height);
        long bad = 0;
        long badHeights = 0;
        for (int ci = 0; ci < 256; ci++) {
            int lx = ci >> 4;
            int lz = ci & 15;
            int topSurface = before.minY - 1;
            int topFloor = before.minY - 1;
            for (int iy = height - 1; iy >= 0; iy--) {
                int code = out[ci * height + iy] & 0xFF;
                BlockState expected = code == UNCHANGED ? before.original(lx, lz, iy) : palette[code];
                BlockState actual = after.original(lx, lz, iy);
                if (expected != actual) {
                    bad++;
                    if (reported.getAndIncrement() < 24) {
                        LOGGER.warn("surface write differs at {} {} {}: meant {} found {} (code {})",
                                chunk.getPos().getMinBlockX() + lx, before.minY + iy, chunk.getPos().getMinBlockZ() + lz,
                                expected, actual, code);
                    }
                }
                if (topSurface < before.minY && !actual.isAir()) topSurface = before.minY + iy;
                if (topFloor < before.minY && actual.blocksMotion()) topFloor = before.minY + iy;
            }
            int hs = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, lx, lz);
            int ho = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz);
            if (hs != topSurface || ho != topFloor) {
                badHeights++;
                if (reported.getAndIncrement() < 24) {
                    LOGGER.warn("surface heightmap differs at column {} {}: surface {} vs {}, floor {} vs {}",
                            chunk.getPos().getMinBlockX() + lx, chunk.getPos().getMinBlockZ() + lz,
                            hs, topSurface, ho, topFloor);
                }
            }
        }
        writeCompared.addAndGet(256L * height);
        writeMismatches.addAndGet(bad);
        heightMismatches.addAndGet(badHeights);
    }

    private static boolean decline() {
        declined.incrementAndGet();
        return false;
    }

    /** Writes the device's answer into the chunk. */
    private static void apply(ChunkAccess chunk, Extracted before, byte[] out, int[] ranges, BlockState[] palette) {
        final int minY = before.minY;
        final int height = before.height;
        final int minX = chunk.getPos().getMinBlockX();
        final int minZ = chunk.getPos().getMinBlockZ();
        final boolean[] fluid = new boolean[palette.length];
        for (int i = 0; i < palette.length; i++) fluid[i] = !palette[i].getFluidState().isEmpty();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean any = false;
        for (int s = 0; s < (height >> 4); s++) {
            final int iy0 = s << 4;
            int count = 0;
            for (int ci = 0; ci < 256; ci++) {
                int lo = Math.max(ranges[ci * 2], iy0);
                int hi = Math.min(ranges[ci * 2 + 1], iy0 + 15);
                for (int iy = lo; iy <= hi; iy++) {
                    if ((out[ci * height + iy] & 0xFF) != UNCHANGED) count++;
                }
            }
            if (count == 0) continue;
            any = true;
            LevelChunkSection section = chunk.getSection(s);
            Section data = before.sections[s];
            boolean repacked = count > PATCH_THRESHOLD && data != null && repack(section, data, out, ranges, palette, height, s);
            if (repacked) {
                sectionsRepacked.incrementAndGet();
            }
            for (int ci = 0; ci < 256; ci++) {
                int lo = Math.max(ranges[ci * 2], iy0);
                int hi = Math.min(ranges[ci * 2 + 1], iy0 + 15);
                if (lo > hi) continue;
                int lx = ci >> 4;
                int lz = ci & 15;
                for (int iy = lo; iy <= hi; iy++) {
                    int code = out[ci * height + iy] & 0xFF;
                    if (code == UNCHANGED) continue;
                    BlockState state = palette[code];
                    if (!repacked) section.setBlockState(lx, iy & 15, lz, state, false);
                    if (fluid[code]) chunk.markPosForPostprocessing(pos.set(minX + lx, minY + iy, minZ + lz));
                }
            }
            blocksSet.addAndGet(count);
        }
        if (any) {
            Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE_WG, Heightmap.Types.OCEAN_FLOOR_WG));
        }
    }

    /**
     * Rewrites a whole section: the states it had, with the changes, packed into a fresh
     * palette and read back in through the container's own deserialiser.
     *
     * @return false when the section would need a global palette, which the caller then sets
     *         block by block
     */
    private static boolean repack(LevelChunkSection section, Section data, byte[] out, int[] ranges,
                                  BlockState[] palette, int height, int s) {
        // A section with a global palette is rare and its ids would need a lookup each; it
        // takes its changes one by one.
        if (data.palette == null) return false;
        // The section's own palette stays as it is, by id; the states the rules placed are
        // appended, so only the changed blocks are looked up.
        List<BlockState> states = new ArrayList<>(data.palette.length + 8);
        java.util.Collections.addAll(states, data.palette);
        IdentityHashMap<BlockState, Integer> index = new IdentityHashMap<>();
        for (int i = 0; i < data.palette.length; i++) index.putIfAbsent(data.palette[i], i);
        int[] ids = data.ids != null ? data.ids.clone() : new int[4096];
        final int iy0 = s << 4;
        for (int ci = 0; ci < 256; ci++) {
            int lo = Math.max(ranges[ci * 2], iy0);
            int hi = Math.min(ranges[ci * 2 + 1], iy0 + 15);
            if (lo > hi) continue;
            int lx = ci >> 4;
            int lz = ci & 15;
            for (int iy = lo; iy <= hi; iy++) {
                int code = out[ci * height + iy] & 0xFF;
                if (code == UNCHANGED) continue;
                BlockState state = palette[code];
                Integer id = index.get(state);
                if (id == null) {
                    id = states.size();
                    states.add(state);
                    index.put(state, id);
                }
                ids[((iy & 15) << 8) | (lz << 4) | lx] = id;
            }
        }
        int n = states.size();
        if (n > 256) return false;
        // The container's own choice of layout for this many states: a single value, a linear
        // palette of four bits, or a hash palette of the bits the count needs.
        int bits = n <= 1 ? 0 : Math.max(4, Mth.ceillog2(n));
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(64 + 4096));
        buf.writeByte(bits);
        if (bits == 0) {
            buf.writeVarInt(Block.BLOCK_STATE_REGISTRY.getId(states.get(0)));
            buf.writeVarInt(0);
        } else {
            buf.writeVarInt(n);
            for (BlockState state : states) buf.writeVarInt(Block.BLOCK_STATE_REGISTRY.getId(state));
            int perLong = 64 / bits;
            int words = (4096 + perLong - 1) / perLong;
            long[] packed = new long[words];
            for (int i = 0; i < 4096; i++) {
                packed[i / perLong] |= (long) ids[i] << ((i % perLong) * bits);
            }
            buf.writeVarInt(words);
            for (long word : packed) buf.writeLong(word);
        }
        section.getStates().read(buf);
        section.recalcBlockCounts();
        return true;
    }

    /** Under verification: compares the device's answer with what vanilla wrote. */
    public static void verifyAfter(ChunkAccess chunk) {
        Pending pending = PENDING.get();
        if (pending == null) return;
        PENDING.remove();
        Extracted before = pending.before;
        Extracted after = extract(chunk, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                before.minY, before.height);
        int height = before.height;
        long bad = 0;
        for (int ci = 0; ci < 256; ci++) {
            int lx = ci >> 4;
            int lz = ci & 15;
            for (int iy = 0; iy < height; iy++) {
                int code = pending.out[ci * height + iy] & 0xFF;
                BlockState expected = code == UNCHANGED ? before.original(lx, lz, iy)
                        : code < pending.palette.length ? pending.palette[code] : null;
                BlockState actual = after.original(lx, lz, iy);
                if (expected != actual) {
                    bad++;
                    if (reported.getAndIncrement() < 24) {
                        LOGGER.warn("surface differs at {} {} {}: device {} vanilla {} (code {}, range {}..{})",
                                chunk.getPos().getMinBlockX() + lx, before.minY + iy, chunk.getPos().getMinBlockZ() + lz,
                                expected, actual, code, pending.ranges[ci * 2], pending.ranges[ci * 2 + 1]);
                    }
                }
            }
        }
        verified.addAndGet(256L * height);
        mismatches.addAndGet(bad);
    }

    // ---------------------------------------------------------------------------------------
    // the surface decided ahead

    /** Whether surfaces are decided in batches on the prefetch threads before their step runs. */
    private static final boolean AHEAD = !"false".equalsIgnoreCase(System.getProperty("c2me.gpu.surfaceAhead", "true"));
    /** Results kept per dimension until their surface step takes them. */
    private static final int AHEAD_KEEP = Math.max(64, Integer.getInteger("c2me.gpu.surfaceAheadChunks", 16384));
    /** How long a drain waits for more jobs when it holds less than a batch. */
    private static final long AHEAD_LINGER_NANOS = Math.max(0L, Long.getLong("c2me.gpu.surfaceLingerMicros", 2000L)) * 1000L;

    /** Threads that drain the surface jobs; the fill's own threads would queue them behind fills. */
    private static final java.util.concurrent.ExecutorService AHEAD_THREADS = java.util.concurrent.Executors.newFixedThreadPool(
            Math.max(1, Integer.getInteger("c2me.gpu.surfaceAheadThreads", 2)), runnable -> {
                Thread thread = new Thread(runnable, "C2ME GPU surface-ahead");
                thread.setDaemon(true);
                return thread;
            });

    private static final int JOB_WAITING = 0;
    private static final int JOB_PENDING = 1;
    private static final int JOB_DECIDED = 2;
    private static final int JOB_FAILED = 3;
    private static final int JOB_ABANDONED = 4;

    /** One chunk's surface decided ahead: the fill it is decided from, then the result. */
    private static final class Job {
        final int chunkX;
        final int chunkZ;
        final long created = System.nanoTime();
        /** The fill's bytes, until the decision is made. */
        volatile byte[] fill;
        volatile long codesHash;
        volatile long gridHash;
        volatile byte[] out;
        volatile int[] ranges;
        volatile int state = JOB_WAITING;

        Job(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }

    /** One dimension's surfaces decided ahead. */
    private static final class SurfaceAhead {
        final CLFillProgram program;
        final CLSurfaceRules.Spec spec;
        /** Surface class per fill code. */
        final byte[] classOf;
        /** Surface table index per biome table index, or -1. */
        final int[] biomeIndex;
        final Map<Long, Job> jobs = new ConcurrentHashMap<>();
        final java.util.concurrent.ConcurrentLinkedQueue<Job> pending = new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.concurrent.ConcurrentLinkedQueue<Long> order = new java.util.concurrent.ConcurrentLinkedQueue<>();

        SurfaceAhead(CLFillProgram program, CLSurfaceRules.Spec spec, byte[] classOf, int[] biomeIndex) {
            this.program = program;
            this.spec = spec;
            this.classOf = classOf;
            this.biomeIndex = biomeIndex;
        }
    }

    private static final Map<CLFillProgram, SurfaceAhead> AHEADS = new ConcurrentHashMap<>();

    /**
     * Queues a chunk's surface to be decided once its fill is, from the references step,
     * which is the first that knows whether the noise step will fill the chunk with a beard.
     *
     * <p>The decision is made on the prefetch threads in batches, from the fill's own bytes
     * and the biomes the device decided for the chunk and its neighbours. The surface step
     * takes it only if the chunk it finds holds exactly those blocks and biomes.
     */
    public static void prefetch(WorldGenRegion region, RandomState randomState, ChunkAccess chunk, boolean beard) {
        if (!AHEAD || !Config.surface) return;
        CLFillProgram program = GpuFill.programFor(randomState);
        CLSurfaceRules.Spec spec = GpuFill.surfaceFor(randomState);
        if (program == null || spec == null || !program.hasSurface()) return;
        if (chunk.getMinBuildHeight() != spec.minY() || chunk.getHeight() != spec.height()) return;
        SurfaceAhead ahead = aheadFor(program, spec, region, randomState);
        if (ahead == null) return;
        int chunkX = chunk.getPos().x;
        int chunkZ = chunk.getPos().z;
        long key = net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ);
        if (ahead.jobs.containsKey(key)) return;
        java.util.concurrent.CompletableFuture<GpuColumns.Entry> fill =
                GpuColumns.fillFuture(randomState, chunkX, chunkZ, beard);
        if (fill == null) {
            aheadUnavailable.incrementAndGet();
            return;
        }
        Job job = new Job(chunkX, chunkZ);
        if (ahead.jobs.putIfAbsent(key, job) != null) return;
        ahead.order.add(key);
        while (ahead.jobs.size() > AHEAD_KEEP) {
            Long oldest = ahead.order.poll();
            if (oldest == null) break;
            ahead.jobs.remove(oldest);
        }
        aheadQueued.incrementAndGet();
        fill.thenAccept(entry -> {
            byte[] codes = entry == null ? null : entry.codes();
            if (codes == null) {
                job.state = JOB_FAILED;
                aheadUnavailable.incrementAndGet();
                return;
            }
            job.fill = codes;
            job.state = JOB_PENDING;
            ahead.pending.add(job);
            AHEAD_THREADS.execute(() -> drain(ahead, randomState));
        });
    }

    private static SurfaceAhead aheadFor(CLFillProgram program, CLSurfaceRules.Spec spec, WorldGenRegion region,
                                         RandomState randomState) {
        SurfaceAhead ahead = AHEADS.get(program);
        if (ahead != null) return ahead;
        CLFillProgram.Shape shape = program.shape();
        // The grid is read from the biomes decided with the fill, which cover the fill's
        // range; the surface wants the chunk's, and the two are one range or the biome step
        // declines the device anyway.
        if (!shape.biomes() || shape.fillMinY() != spec.minY() || shape.fillHeight() != spec.height()) return null;
        Tables tables = tablesFor(program, spec, region);
        if (tables == null) return null;
        Holder<Biome>[] holders = GpuBiomes.holdersFor(program);
        BlockState[] palette = GpuFill.paletteFor(randomState);
        if (holders == null || palette == null) return null;
        int[] biomeIndex = new int[holders.length];
        for (int i = 0; i < holders.length; i++) {
            Integer index = holders[i] == null ? null : tables.index.get(holders[i]);
            biomeIndex[i] = index == null ? -1 : index;
        }
        byte[] classOf = new byte[16];
        for (int code = 0; code < 16; code++) {
            BlockState state = code < palette.length ? palette[code] : null;
            if (state == null) {
                // What the bulk write places for the code: the default block for 0, nothing --
                // so air -- for any other code without a state.
                classOf[code] = (byte) (code == 0 ? CLASS_DEFAULT : CLASS_AIR);
            } else {
                classOf[code] = classify(state, spec.defaultBlock());
            }
        }
        ahead = new SurfaceAhead(program, spec, classOf, biomeIndex);
        SurfaceAhead existing = AHEADS.putIfAbsent(program, ahead);
        return existing != null ? existing : ahead;
    }

    /** One prefetch thread's turn: up to a batch of pending jobs in one dispatch. */
    private static void drain(SurfaceAhead ahead, RandomState randomState) {
        int max = CLFillProgram.SURF_MAX_MEMBERS;
        java.util.List<Job> batch = new java.util.ArrayList<>(max);
        collectJobs(ahead, batch, max);
        if (batch.isEmpty()) return;
        if (batch.size() < max && AHEAD_LINGER_NANOS > 0L) {
            long until = System.nanoTime() + AHEAD_LINGER_NANOS;
            while (batch.size() < max && System.nanoTime() < until) {
                java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
                collectJobs(ahead, batch, max);
            }
        }
        int height = ahead.spec.height();
        int rows = ahead.spec.rows();
        int codesBytes = 256 * height;
        int gridInts = 36 * rows;
        java.util.List<Job> live = new java.util.ArrayList<>(batch.size());
        java.util.List<int[]> grids = new java.util.ArrayList<>(batch.size());
        for (Job job : batch) {
            int[] grid = gridAhead(ahead, randomState, job.chunkX, job.chunkZ, rows);
            if (grid == null || job.fill == null || job.fill.length != codesBytes) {
                job.state = JOB_FAILED;
                job.fill = null;
                aheadUnavailable.incrementAndGet();
                continue;
            }
            live.add(job);
            grids.add(grid);
        }
        if (!live.isEmpty()) {
            int n = live.size();
            int[] params = new int[CLFillProgram.PARAMS * n];
            byte[] codes = new byte[codesBytes * n];
            int[] grid = new int[gridInts * n];
            byte[] out = new byte[codesBytes * n];
            int[] ranges = new int[512 * n];
            byte[] classOf = ahead.classOf;
            for (int i = 0; i < n; i++) {
                Job job = live.get(i);
                params[i * CLFillProgram.PARAMS] = job.chunkX << 4;
                params[i * CLFillProgram.PARAMS + 1] = job.chunkZ << 4;
                byte[] fill = job.fill;
                int at = i * codesBytes;
                for (int b = 0; b < codesBytes; b++) codes[at + b] = classOf[fill[b] & 15];
                System.arraycopy(grids.get(i), 0, grid, i * gridInts, gridInts);
                job.codesHash = hash(codes, at, codesBytes);
                job.gridHash = hash(grids.get(i));
            }
            long began = System.nanoTime();
            boolean done = false;
            try {
                ahead.program.evaluateSurfaceBatch(n, params, codes, grid, out, ranges);
                done = true;
            } catch (Throwable t) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("Deciding surfaces ahead on the GPU failed; their steps dispatch their own", t);
                }
            }
            aheadNanos.addAndGet(System.nanoTime() - began);
            aheadDispatches.incrementAndGet();
            for (int i = 0; i < n; i++) {
                Job job = live.get(i);
                job.fill = null;
                if (done) {
                    job.out = java.util.Arrays.copyOfRange(out, i * codesBytes, (i + 1) * codesBytes);
                    job.ranges = java.util.Arrays.copyOfRange(ranges, i * 512, (i + 1) * 512);
                    job.state = JOB_DECIDED;
                } else {
                    job.state = JOB_FAILED;
                }
            }
            if (done) aheadDecided.addAndGet(n);
        }
        if (!ahead.pending.isEmpty()) AHEAD_THREADS.execute(() -> drain(ahead, randomState));
    }

    private static void collectJobs(SurfaceAhead ahead, java.util.List<Job> batch, int max) {
        Job job;
        while (batch.size() < max && (job = ahead.pending.poll()) != null) {
            if (job.state != JOB_PENDING || job.fill == null) continue;
            batch.add(job);
        }
    }

    /**
     * The six-by-six quart grid from the biomes decided with the fills of the chunk and its
     * neighbours, as surface table indices; null if any of them is not decided or not known.
     */
    private static int[] gridAhead(SurfaceAhead ahead, RandomState randomState, int chunkX, int chunkZ, int rows) {
        int[] grid = new int[GRID_SIDE * GRID_SIDE * rows];
        int[] biomeIndex = ahead.biomeIndex;
        int lastCx = Integer.MIN_VALUE;
        int lastCz = Integer.MIN_VALUE;
        int[] biomes = null;
        for (int gx = 0; gx < GRID_SIDE; gx++) {
            int qx = (chunkX << 2) - 1 + gx;
            int cx = qx >> 2;
            int lx = qx & 3;
            for (int gz = 0; gz < GRID_SIDE; gz++) {
                int qz = (chunkZ << 2) - 1 + gz;
                int cz = qz >> 2;
                int lz = qz & 3;
                if (cx != lastCx || cz != lastCz) {
                    GpuColumns.Entry entry = GpuColumns.peekEntry(randomState, cx, cz);
                    biomes = entry == null ? null : entry.biomes();
                    lastCx = cx;
                    lastCz = cz;
                }
                if (biomes == null || biomes.length < rows * 16) return null;
                int at = (gx * GRID_SIDE + gz) * rows;
                for (int row = 0; row < rows; row++) {
                    int b = biomes[row * 16 + lx * 4 + lz];
                    if (b < 0 || b >= biomeIndex.length) return null;
                    int index = biomeIndex[b];
                    if (index < 0) return null;
                    grid[at + row] = index;
                }
            }
        }
        return grid;
    }

    /** The chunk's job, if one was queued and is still held; removed either way. */
    private static Job takeJob(CLFillProgram program, int chunkX, int chunkZ) {
        SurfaceAhead ahead = AHEADS.get(program);
        if (ahead == null) return null;
        return ahead.jobs.remove(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ));
    }

    private static long hash(byte[] data, int from, int length) {
        long h = 0xcbf29ce484222325L;
        for (int i = from; i < from + length; i++) {
            h ^= data[i] & 0xFF;
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static long hash(int[] data) {
        long h = 0xcbf29ce484222325L;
        for (int v : data) {
            h ^= v & 0xFFFFFFFFL;
            h *= 0x100000001b3L;
        }
        return h;
    }

    public static String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("   surface: ").append(chunks.get()).append(" chunks on GPU, ")
                .append(declined.get()).append(" declined, ")
                .append(extensions.get()).append(" with extensions on CPU, ")
                .append(blocksSet.get()).append(" blocks placed, ")
                .append(sectionsRepacked.get()).append(" sections repacked");
        long n = Math.max(1, chunks.get());
        long d = Math.max(1, dispatched.get());
        sb.append(" (per chunk: read ").append(readNanos.get() / n / 1000).append(" us, biomes ")
                .append(gridNanos.get() / n / 1000).append(" us, dispatch ")
                .append(dispatchNanos.get() / d / 1000).append(" us over ").append(dispatched.get())
                .append(" dispatched, write ").append(applyNanos.get() / n / 1000).append(" us)\n");
        if (AHEAD) {
            long ad = Math.max(1, aheadDispatches.get());
            sb.append("   surface ahead: ").append(aheadQueued.get()).append(" queued, ")
                    .append(aheadDecided.get()).append(" decided in ").append(aheadDispatches.get())
                    .append(" dispatches (").append(String.format("%.1f", aheadDecided.get() / (double) ad))
                    .append(" per dispatch, ").append(aheadNanos.get() / ad / 1000).append(" us each), ")
                    .append(aheadTaken.get()).append(" taken by the surface step, ")
                    .append(aheadRejected.get()).append(" rejected, ")
                    .append(aheadLate.get()).append(" late (").append(lateWaiting.get()).append(" still waiting for the fill, ")
                    .append(latePending.get()).append(" queued), ")
                    .append(aheadUnavailable.get()).append(" unavailable; slack ")
                    .append(slackNanos.get() / Math.max(1, slackCount.get()) / 1000000).append(" ms average, ")
                    .append(slackUnder20ms.get()).append(" under 20 ms\n");
        }
        if (VERIFY) {
            sb.append("   surface verification: ").append(verified.get()).append(" blocks compared, ")
                    .append(mismatches.get()).append(" differ\n");
        }
        if (VERIFY_WRITE) {
            sb.append("   surface write verification: ").append(writeCompared.get()).append(" blocks compared, ")
                    .append(writeMismatches.get()).append(" differ, ")
                    .append(heightMismatches.get()).append(" heightmap columns differ\n");
        }
        return sb.toString();
    }
}
