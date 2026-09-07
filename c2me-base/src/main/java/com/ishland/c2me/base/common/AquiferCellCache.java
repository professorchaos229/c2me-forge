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

package com.ishland.c2me.base.common;

import com.google.common.collect.MapMaker;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The cross-chunk cache of aquifer cell fluid statuses, one table per dimension.
 *
 * <p>A cell is shared by every chunk within three of it and its status is a pure function of
 * its position and the dimension's random state, so whoever computes it first -- the noise
 * step, a carver probing the aquifer, or the device, which decides cells for the block fill
 * and hands them back -- can leave it here for the rest. Lives in c2me-base so that the
 * optimised aquifer, which reads and writes it, and the GPU module, which seeds it, need not
 * know about each other.
 *
 * <p>Lock-free: each slot holds an immutable entry, a reader sees a whole entry or another
 * whole entry, two writers of the same cell write equal values, and a collision overwrites,
 * which is eviction by hash.
 */
public final class AquiferCellCache {

    /** One cell's cached status, with the packed jittered position it belongs to. */
    public record Entry(long location, Aquifer.FluidStatus status) {
    }

    /**
     * Slots per dimension. Sized for the working set, not for a guess.
     *
     * <p>2^17 was the first choice and it was measured wrong: a 4,225-chunk pregeneration
     * touches 135,200 distinct cells, a load factor of 1.03, so the table evicted live entries
     * as fast as it filled and recovered only a third of the redundancy where the reuse factor
     * is 9.6x. 2^20 puts the load at 0.13, where collisions are rare. The cost is one 4 MB
     * reference array per dimension that actually generates, allocated lazily.
     */
    public static final int SIZE = Integer.highestOneBit(Math.max(1 << 12,
            Integer.getInteger("c2me.aquiferCacheSlots", 1 << 20)));

    /**
     * Keyed weakly by the aquifer's positional random factory, which is created once per
     * dimension's random state and stays reachable from the loaded world; once the dimension
     * unloads, both the key and its table become collectable.
     */
    private static final ConcurrentMap<PositionalRandomFactory, AtomicReferenceArray<Entry>> TABLES =
            new MapMaker().weakKeys().makeMap();

    private AquiferCellCache() {
    }

    public static AtomicReferenceArray<Entry> table(PositionalRandomFactory factory) {
        return TABLES.computeIfAbsent(factory, unused -> new AtomicReferenceArray<>(SIZE));
    }

    public static int slot(long location) {
        return (int) HashCommon.mix(location) & (SIZE - 1);
    }

    /** The cached status for a cell's packed position, or null. */
    public static Aquifer.FluidStatus get(AtomicReferenceArray<Entry> table, long location) {
        Entry entry = table.get(slot(location));
        return entry != null && entry.location() == location ? entry.status() : null;
    }

    public static void put(AtomicReferenceArray<Entry> table, long location, Aquifer.FluidStatus status) {
        table.set(slot(location), new Entry(location, status));
    }

    /**
     * Stores a whole cell table the device decided, four ints per cell: x, y, z, and a packed
     * word of fluid level, identity and type as {@code IAquiferCellTable} lays them out.
     *
     * <p>The identity says which of vanilla's three status objects the cell holds; the two
     * shared ones must be the very objects the fluid picker hands out, because the optimised
     * aquifer compares statuses by reference.
     *
     * @return the statuses, in the table's order, for a caller that also wants them
     */
    public static Aquifer.FluidStatus[] seed(PositionalRandomFactory factory, int[] cells,
                                             BlockState defaultFluid, Aquifer.FluidStatus sharedWater,
                                             Aquifer.FluidStatus sharedLava) {
        AtomicReferenceArray<Entry> table = table(factory);
        BlockState lava = Blocks.LAVA.defaultBlockState();
        int n = cells.length / 4;
        Aquifer.FluidStatus[] statuses = new Aquifer.FluidStatus[n];
        for (int i = 0; i < n; i++) {
            int packed = cells[i * 4 + 3];
            int identity = (packed >> 1) & 3;
            Aquifer.FluidStatus status;
            if (identity == 1) {
                status = sharedWater;
            } else if (identity == 2) {
                status = sharedLava;
            } else {
                status = new Aquifer.FluidStatus(packed >> 3, (packed & 1) != 0 ? lava : defaultFluid);
            }
            statuses[i] = status;
            put(table, BlockPos.asLong(cells[i * 4], cells[i * 4 + 1], cells[i * 4 + 2]), status);
        }
        return statuses;
    }
}
