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

package com.ishland.c2me.base.common.theinterface;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;

/**
 * An aquifer that can hand out its whole cell grid at once.
 *
 * <p>Vanilla resolves a cell's fluid status lazily, the first time a block probes it. A GPU
 * that is about to decide every block of the chunk needs all of them up front, in a form it
 * can index: four ints per cell -- the cell's jittered position and a packed word carrying the
 * fluid level, which fluid, and whether the status is one of the two shared objects the global
 * fluid picker hands out (the optimised aquifer compares statuses by identity to decide whether
 * a fluid needs a tick, so identity has to travel with the value).
 *
 * <p>Implemented by the optimised aquifer in the vanilla-worldgen module, which is also where
 * the cross-chunk status cache lives; a caller that finds an aquifer without this interface has
 * no cheap way to the answer and should stay on the CPU.
 */
public interface IAquiferCellTable {

    /** Bits below the fluid level in the packed word. */
    int PACKED_LEVEL_SHIFT = 3;
    /** Identity field: 0 = computed for this cell, 1 = the picker's water, 2 = the picker's lava. */
    int PACKED_IDENTITY_SHIFT = 1;
    int PACKED_IDENTITY_MASK = 3;
    /** Fluid field: 0 = the dimension's default fluid, 1 = lava. */
    int PACKED_TYPE_MASK = 1;

    /** Number of cells in this aquifer's grid, in the aquifer's own index order. */
    int c2me$cellCount();

    /**
     * Writes every cell's status into {@code out}, four ints per cell: x, y, z, packed.
     *
     * @return false if a status holds a fluid other than {@code defaultFluid} or lava, in which
     *         case the table is unusable and the caller must not use it
     */
    boolean c2me$fillCellTable(int[] out, BlockState defaultFluid,
                               Aquifer.FluidStatus sharedWater, Aquifer.FluidStatus sharedLava);

    /**
     * Takes a whole cell table the device decided, in the same layout, as this aquifer's
     * statuses -- so that the carvers and surface rules probing it afterwards find every cell
     * answered rather than recompute what the device did. Also stored in the cross-chunk
     * cache, for the neighbours.
     */
    void c2me$seedCellTable(int[] cells, BlockState defaultFluid,
                            Aquifer.FluidStatus sharedWater, Aquifer.FluidStatus sharedLava);
}
