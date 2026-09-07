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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.feature_scan;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.placement.CountOnEveryLayerPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * The count-on-every-layer placement's column walk, by sections.
 *
 * <p>For every layer it places on, vanilla walks a column from the heightmap down one block
 * at a time, reading each through the region, until it has passed the wanted number of
 * "ground" transitions -- an empty block with a non-empty, non-bedrock block under it. On a
 * pack with caves the walk is long and repeated per layer, and it was 14% of the features step.
 *
 * <p>A transition needs an empty block above a non-empty one, so a section can be walked in
 * one step when its palette says what it holds: a section of only air holds no non-empty block
 * and so no transition, and leaves the walk with an empty block above the next section; a
 * section with no empty block and no bedrock in its palette can only have a transition at its
 * top row, which is checked, and leaves a non-empty block above the next. Everything else is
 * walked row by row exactly as vanilla does. Nothing here draws from the random, and the answer
 * is the one vanilla's walk gives; {@code -Dc2me.verifyLayerScan=true} runs vanilla's walk too
 * and compares every answer.
 */
@Mixin(CountOnEveryLayerPlacement.class)
public abstract class MixinCountOnEveryLayerPlacement {

    @Unique
    private static final Logger c2me$LOGGER = LoggerFactory.getLogger("C2ME");
    @Unique
    private static final boolean c2me$VERIFY = Boolean.getBoolean("c2me.verifyLayerScan");
    @Unique
    private static final AtomicLong c2me$scans = new AtomicLong();
    @Unique
    private static final AtomicLong c2me$sectionsSkipped = new AtomicLong();
    @Unique
    private static final AtomicLong c2me$mismatches = new AtomicLong();
    @Unique
    private static final AtomicLong c2me$reported = new AtomicLong();

    @Unique
    private static final int c2me$MIXED = 0;
    @Unique
    private static final int c2me$ALL_EMPTY = 1;
    @Unique
    private static final int c2me$NO_EMPTY = 2;

    /** An empty block or bedrock: a section whose palette holds neither has at most one transition, at its top. */
    @Unique
    private static final Predicate<BlockState> c2me$EMPTY_OR_BEDROCK = state -> c2me$isEmpty(state) || state.is(Blocks.BEDROCK);

    @Inject(method = "findOnGroundYPosition(Lnet/minecraft/world/level/levelgen/placement/PlacementContext;IIII)I",
            at = @At("HEAD"), cancellable = true)
    private static void c2me$walkBySections(PlacementContext context, int x, int top, int z, int layer,
                                            CallbackInfoReturnable<Integer> cir) {
        int fast = c2me$walk(context, x, top, z, layer);
        if (fast == Integer.MIN_VALUE) return;
        if (c2me$VERIFY) {
            int slow = c2me$vanillaWalk(context, x, top, z, layer);
            if (slow != fast) {
                c2me$mismatches.incrementAndGet();
                if (c2me$reported.getAndIncrement() < 16) {
                    c2me$LOGGER.warn("layer scan differs at {} {} from y {} layer {}: sections {}, vanilla {}", x, z, top, layer, fast, slow);
                }
                cir.setReturnValue(slow);
                return;
            }
        }
        long n = c2me$scans.incrementAndGet();
        if (n % 200_000 == 0) {
            c2me$LOGGER.info("layer scans: {} walked, {} sections taken in one step{}", n, c2me$sectionsSkipped.get(),
                    c2me$VERIFY ? ", " + c2me$mismatches.get() + " differ from vanilla" : "");
        }
        cir.setReturnValue(fast);
    }

    /** Vanilla's walk, through the context, or {@link Integer#MIN_VALUE} when the column is out of the chunk's range. */
    @Unique
    private static int c2me$walk(PlacementContext context, int x, int top, int z, int layer) {
        ChunkAccess chunk = context.getLevel().getChunk(x >> 4, z >> 4);
        int minY = chunk.getMinBuildHeight();
        if (top < minY || top >= chunk.getMaxBuildHeight()) return Integer.MIN_VALUE;
        LevelChunkSection[] sections = chunk.getSections();
        int lx = x & 15;
        int lz = z & 15;
        boolean aboveEmpty = c2me$isEmpty(sections[(top - minY) >> 4].getBlockState(lx, top & 15, lz));
        int count = 0;
        int j = top;
        while (j >= minY + 1) {
            int below = j - 1;
            int sectionIndex = (below - minY) >> 4;
            LevelChunkSection section = sections[sectionIndex];
            if (((below - minY) & 15) == 15) {
                // The walk is at a section's top row and will pass the whole section.
                int kind = c2me$classify(section);
                if (kind == c2me$ALL_EMPTY) {
                    c2me$sectionsSkipped.incrementAndGet();
                    aboveEmpty = true;
                    j = minY + (sectionIndex << 4);
                    continue;
                }
                if (kind == c2me$NO_EMPTY) {
                    c2me$sectionsSkipped.incrementAndGet();
                    if (aboveEmpty) {
                        if (count == layer) return j;
                        count++;
                    }
                    aboveEmpty = false;
                    j = minY + (sectionIndex << 4);
                    continue;
                }
            }
            BlockState state = section.getBlockState(lx, below & 15, lz);
            boolean empty = c2me$isEmpty(state);
            if (!empty && aboveEmpty && !state.is(Blocks.BEDROCK)) {
                if (count == layer) return j;
                count++;
            }
            aboveEmpty = empty;
            j--;
        }
        return Integer.MAX_VALUE;
    }

    @Unique
    private static int c2me$classify(LevelChunkSection section) {
        if (section.hasOnlyAir()) return c2me$ALL_EMPTY;
        if (!section.getStates().maybeHas(c2me$EMPTY_OR_BEDROCK)) return c2me$NO_EMPTY;
        return c2me$MIXED;
    }

    /** Vanilla's walk, verbatim, through the context. */
    @Unique
    private static int c2me$vanillaWalk(PlacementContext context, int x, int y, int z, int layer) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
        int i = 0;
        BlockState state = context.getBlockState(pos);
        for (int j = y; j >= context.getMinBuildHeight() + 1; --j) {
            pos.setY(j - 1);
            BlockState below = context.getBlockState(pos);
            if (!c2me$isEmpty(below) && c2me$isEmpty(state) && !below.is(Blocks.BEDROCK)) {
                if (i == layer) {
                    return pos.getY() + 1;
                }
                ++i;
            }
            state = below;
        }
        return Integer.MAX_VALUE;
    }

    @Unique
    private static boolean c2me$isEmpty(BlockState state) {
        return state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.LAVA);
    }
}
