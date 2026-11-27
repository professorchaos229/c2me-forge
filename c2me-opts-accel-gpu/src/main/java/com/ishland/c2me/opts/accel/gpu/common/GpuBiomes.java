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

import com.ishland.c2me.opts.accel.gpu.mixin.access.IMultiNoiseBiomeSourceAccess;
import com.ishland.c2me.opts.accel.gpu.runtime.CLFillProgram;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decides a chunk's biomes on the device.
 *
 * <p>The biome step samples six climate functions at every quart of the chunk and searches
 * the dimension's biome list for the nearest parameter box. Both halves are the device's kind
 * of work, and the sampling is the same density-function evaluation the fill program already
 * does; so the program carries the six climate graphs and the biome table, decides the
 * chunk's biomes as part of deciding it ahead, and the biome step writes the answers into the
 * chunk with vanilla's own loop through a resolver that reads them.
 *
 * <p>Only a plain {@link MultiNoiseBiomeSource} qualifies -- a mod's source may search
 * differently -- and only a chunk that neither blends with old terrain nor carries below-zero
 * retrogen, since both wrap the resolver with logic the device does not have.
 */
public final class GpuBiomes {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Also let the CPU decide every quart and compare. */
    public static final boolean VERIFY = Boolean.getBoolean("c2me.gpu.verifyBiomes");

    /** Longs per table entry on the device: six ranges, the offset, padding to sixteen. */
    public static final int ENTRY = 16;

    /** One biome list per program, in the order the table was uploaded. */
    private record Table(Climate.ParameterList<Holder<Biome>> list, Holder<Biome>[] holders) {
    }

    private static final Map<CLFillProgram, Table> TABLES = new ConcurrentHashMap<>();

    private static final AtomicLong chunks = new AtomicLong();
    private static final AtomicLong synchronous = new AtomicLong();
    private static final AtomicLong declined = new AtomicLong();
    private static final AtomicLong verified = new AtomicLong();
    private static final AtomicLong mismatches = new AtomicLong();
    private static final AtomicLong reported = new AtomicLong();

    private GpuBiomes() {
    }

    /**
     * Makes sure the program carries the source's biome table, uploading it the first time.
     *
     * @return the holders in table order, or null when the device cannot decide biomes for
     *         this source
     */
    @SuppressWarnings("unchecked")
    static Holder<Biome>[] tableFor(CLFillProgram program, MultiNoiseBiomeSource source) {
        Climate.ParameterList<Holder<Biome>> list = ((IMultiNoiseBiomeSourceAccess) source).c2me$parameters();
        Table table = TABLES.get(program);
        if (table != null) {
            // A dimension has one biome source; a different list here would mean the source
            // rebuilt it, and then the uploaded table would be stale.
            return table.list() == list ? table.holders() : null;
        }
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> values = list.values();
        if (values.isEmpty()) return null;
        long[] entries = new long[values.size() * ENTRY];
        Holder<Biome>[] holders = new Holder[values.size()];
        for (int i = 0; i < values.size(); i++) {
            Climate.ParameterPoint point = values.get(i).getFirst();
            int at = i * ENTRY;
            entries[at] = point.temperature().min();
            entries[at + 1] = point.temperature().max();
            entries[at + 2] = point.humidity().min();
            entries[at + 3] = point.humidity().max();
            entries[at + 4] = point.continentalness().min();
            entries[at + 5] = point.continentalness().max();
            entries[at + 6] = point.erosion().min();
            entries[at + 7] = point.erosion().max();
            entries[at + 8] = point.depth().min();
            entries[at + 9] = point.depth().max();
            entries[at + 10] = point.weirdness().min();
            entries[at + 11] = point.weirdness().max();
            entries[at + 12] = point.offset();
            holders[i] = values.get(i).getSecond();
        }
        synchronized (TABLES) {
            table = TABLES.get(program);
            if (table == null) {
                program.setBiomeTable(entries, values.size());
                table = new Table(list, holders);
                TABLES.put(program, table);
                LOGGER.info("Biome table uploaded to the GPU: {} entries", values.size());
            }
        }
        return table.list() == list ? table.holders() : null;
    }

    /** Whether the program's biome table is in place, so a chunk decided ahead can include biomes. */
    static boolean ready(CLFillProgram program) {
        return TABLES.containsKey(program);
    }

    /** The biomes the program's table indices stand for, or null while the table is not uploaded. */
    static Holder<Biome>[] holdersFor(CLFillProgram program) {
        Table table = TABLES.get(program);
        return table == null ? null : table.holders();
    }

    /**
     * A resolver answering from the device's decision for one chunk, or null when the device
     * cannot decide this chunk.
     *
     * <p>Taken from the chunk decided ahead when it carries biomes; otherwise one small
     * dispatch of the climate kernels alone.
     */
    public static BiomeResolver resolverFor(RandomState randomState, MultiNoiseBiomeSource source,
                                            ChunkAccess chunk) {
        CLFillProgram program = GpuFill.programFor(randomState);
        if (program == null) return decline();
        CLFillProgram.Shape shape = program.shape();
        if (!shape.biomes()) return decline();
        if (chunk.getMinBuildHeight() != shape.fillMinY() || chunk.getHeight() != shape.fillHeight()) {
            return decline();
        }
        Holder<Biome>[] holders;
        try {
            holders = tableFor(program, source);
        } catch (RuntimeException | LinkageError t) {
            if (reported.getAndIncrement() < 16) {
                LOGGER.warn("GPU biome table initialization failed; using CPU biomes", t);
            }
            return decline();
        }
        if (holders == null) return decline();
        int chunkX = chunk.getPos().x;
        int chunkZ = chunk.getPos().z;
        int[] indices = GpuColumns.takeBiomes(randomState, chunkX, chunkZ);
        if (indices == null) {
            int[] params = new int[CLFillProgram.PARAMS];
            params[0] = chunkX << 4;
            params[1] = chunkZ << 4;
            indices = new int[shape.quarts()];
            try {
                program.evaluateBiomes(params, indices);
            } catch (Throwable t) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("GPU biome decision failed; this chunk's biomes come from the CPU", t);
                }
                return decline();
            }
            synchronous.incrementAndGet();
        }
        // Validate the entire answer before a caller can cancel vanilla generation.
        int expected = (shape.fillHeight() >> 2) * 16;
        if (indices.length != expected) {
            if (reported.getAndIncrement() < 16) {
                LOGGER.warn("GPU biome result has {} entries, expected {}; using CPU biomes", indices.length, expected);
            }
            return decline();
        }
        for (int index : indices) {
            if (index < 0 || index >= holders.length || holders[index] == null) {
                if (reported.getAndIncrement() < 16) {
                    LOGGER.warn("Invalid GPU biome index {}; using CPU biomes", index);
                }
                return decline();
            }
        }
        chunks.incrementAndGet();
        final int[] chosen = indices;
        final int minQuartY = shape.fillMinY() >> 2;
        final int rows = shape.fillHeight() >> 2;
        final int minQuartX = chunkX << 2;
        final int minQuartZ = chunkZ << 2;
        return (qx, qy, qz, sampler) -> {
            int row = qy - minQuartY;
            int lx = qx - minQuartX;
            int lz = qz - minQuartZ;
            if (row < 0 || row >= rows || (lx | lz) < 0 || lx > 3 || lz > 3) {
                // Outside the chunk: a section the height accessor has that the noise range
                // does not. Not reachable when the ranges matched above; answered by the
                // source itself rather than guessed.
                return source.getNoiseBiome(qx, qy, qz, sampler);
            }
            int index = chosen[row * 16 + lx * 4 + lz];
            return holders[index];
        };
    }

    private static BiomeResolver decline() {
        declined.incrementAndGet();
        return null;
    }

    /** Compares the device's biome for one quart with the source's. */
    public static void recordVerification(Holder<Biome> device, Holder<Biome> cpu, int qx, int qy, int qz) {
        verified.incrementAndGet();
        if (device == cpu) return;
        mismatches.incrementAndGet();
        if (reported.getAndIncrement() < 16) {
            LOGGER.error("GPU/CPU biome mismatch at quart ({}, {}, {}): gpu {} cpu {}", qx, qy, qz,
                    device.unwrapKey().map(k -> k.location().toString()).orElse("?"),
                    cpu.unwrapKey().map(k -> k.location().toString()).orElse("?"));
        }
    }

    public static String describe() {
        long n = chunks.get();
        long d = declined.get();
        if (n + d == 0) return "";
        StringBuilder sb = new StringBuilder(String.format("; biomes: %d chunks on GPU (%d not decided ahead), %d on CPU",
                n, synchronous.get(), d));
        if (VERIFY) {
            sb.append(String.format("; biome verification: %d quarts compared, %d differ",
                    verified.get(), mismatches.get()));
        }
        return sb.toString();
    }
}
