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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.preliminary_surface;

import com.google.common.collect.MapMaker;
import com.ishland.c2me.opts.worldgen.vanilla.common.Config;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.server.level.ColumnPos;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Shares preliminary surface levels between chunks.
 *
 * <p>The aquifer decides a cell's fluid level by looking at the terrain surface around it:
 * thirteen columns per cell, up to three chunks away, each found by walking the initial
 * density down from the top of the world until it turns solid. Vanilla remembers each column
 * per {@link NoiseChunk}, which is per chunk -- so every chunk re-walks the same columns its
 * neighbours already walked, and with cells reaching three chunks out, a column is walked by
 * roughly twenty-five chunks before the generation front moves past it. On a datapack with deep
 * continental noise stacks that walk is most of the aquifer's cost, and the aquifer was measured
 * at a third of all worldgen CPU with the terrain noise itself already on the GPU.
 *
 * <p>The level is a pure function of the column and the dimension's random state: the initial
 * density has no per-chunk input once blending is out of the picture (a chunk that borders old
 * terrain gets no share of the cache, the same rule the density function compiler applies). So
 * one table per {@link RandomState} holds them, sized so that a whole generation front fits
 * without evicting itself.
 *
 * <p>Lock-free by construction. Each slot packs the column key and the level into one long, so
 * a reader sees either a whole entry or a different whole entry, never half of one; two threads
 * computing the same column write the same value; a collision overwrites, which is eviction by
 * hash. Vanilla's per-chunk map stays in front as a first level, so the hot loop inside one
 * chunk is unchanged.
 */
@Mixin(NoiseChunk.class)
public abstract class MixinNoiseChunkPreliminarySurface {

    @Shadow @Final private NoiseSettings noiseSettings;
    @Shadow @Final private int cellHeight;

    /** Slots per dimension; a power of two. 2^19 longs is 4 MiB. */
    @Unique
    private static final int C2ME$SLOTS = Integer.highestOneBit(Math.max(1 << 12,
            Integer.getInteger("c2me.surfaceCacheSlots", 1 << 19)));

    /** Value bits at the bottom of a slot; the rest is the column key. */
    @Unique
    private static final int C2ME$VALUE_BITS = 12;
    @Unique
    private static final long C2ME$VALUE_MASK = (1L << C2ME$VALUE_BITS) - 1;
    /** Encodes {@code Integer.MAX_VALUE}, vanilla's "no surface in this column". */
    @Unique
    private static final long C2ME$NO_SURFACE = C2ME$VALUE_MASK;

    /**
     * One table per dimension, plus the settings it was built under.
     *
     * <p>The settings matter because a column's level is the first solid step of a walk whose
     * start, end and stride they define. A NoiseChunk built with different ones (a height query
     * clamped to a smaller accessor, say) would be asking a different question, so it gets no
     * table rather than a wrong answer.
     */
    @Unique
    private record SharedLevels(int minY, int height, int cellHeight, AtomicLongArray slots) {
    }

    @Unique
    private static final ConcurrentMap<RandomState, SharedLevels> c2me$sharedLevels =
            new MapMaker().weakKeys().makeMap();

    /** This chunk's table, or null when it must not share (blending, mismatched settings). */
    @Unique
    private AtomicLongArray c2me$levels;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void c2me$attachSharedLevels(int cellCountXZ, RandomState randomState, int minX,
                                         int minZ, NoiseSettings settings,
                                         DensityFunctions.BeardifierOrMarker beardifier,
                                         NoiseGeneratorSettings generatorSettings,
                                         Aquifer.FluidPicker fluidPicker, Blender blender,
                                         CallbackInfo ci) {
        if (!Config.cachePreliminarySurfaceLevels) return;
        if (blender != Blender.empty()) return;
        SharedLevels shared = c2me$sharedLevels.computeIfAbsent(randomState, unused ->
                new SharedLevels(this.noiseSettings.minY(), this.noiseSettings.height(),
                        this.cellHeight, new AtomicLongArray(C2ME$SLOTS)));
        if (shared.minY() != this.noiseSettings.minY()
                || shared.height() != this.noiseSettings.height()
                || shared.cellHeight() != this.cellHeight) {
            return;
        }
        this.c2me$levels = shared.slots();
    }

    /**
     * The slot's key half for a column. The column is already quart-aligned by the caller, so
     * two quart coordinates of 26 bits each identify it out to +-33 million blocks -- past the
     * world border -- and leave the low twelve bits for the value.
     */
    @Unique
    private static long c2me$key(long column) {
        long qx = (ColumnPos.getX(column) >> 2) & 0x3FFFFFFL;
        long qz = (ColumnPos.getZ(column) >> 2) & 0x3FFFFFFL;
        return (qx << (C2ME$VALUE_BITS + 26)) | (qz << C2ME$VALUE_BITS);
    }

    @Unique
    private static int c2me$slot(long key) {
        return (int) HashCommon.mix(key) & (C2ME$SLOTS - 1);
    }

    /**
     * Levels are encoded as steps above the world floor, plus one so that an empty slot (all
     * zero) can never read as a real entry for column (0, 0).
     */
    @Unique
    private long c2me$encode(int level) {
        if (level == Integer.MAX_VALUE) return C2ME$NO_SURFACE;
        long steps = (level - this.noiseSettings.minY()) + 1L;
        return steps > 0 && steps < C2ME$NO_SURFACE ? steps : C2ME$NO_SURFACE;
    }

    @Unique
    private int c2me$decode(long value) {
        if (value == C2ME$NO_SURFACE) return Integer.MAX_VALUE;
        return (int) (value - 1) + this.noiseSettings.minY();
    }

    /**
     * Vanilla's per-chunk map has already missed by the time this runs, so this is the second
     * level. A hit here returns without walking the column; a miss lets the walk proceed and
     * {@link #c2me$storeSharedLevel} records what it found.
     */
    @Inject(method = "computePreliminarySurfaceLevel", at = @At("HEAD"), cancellable = true)
    private void c2me$readSharedLevel(long column, CallbackInfoReturnable<Integer> cir) {
        AtomicLongArray levels = this.c2me$levels;
        if (levels == null) return;
        long key = c2me$key(column);
        long entry = levels.get(c2me$slot(key));
        if (entry != 0L && (entry & ~C2ME$VALUE_MASK) == key) {
            cir.setReturnValue(c2me$decode(entry & C2ME$VALUE_MASK));
        }
    }

    /** Not reached on a hit: the HEAD injection returns before the body runs. */
    @Inject(method = "computePreliminarySurfaceLevel", at = @At("RETURN"))
    private void c2me$storeSharedLevel(long column, CallbackInfoReturnable<Integer> cir) {
        AtomicLongArray levels = this.c2me$levels;
        if (levels == null) return;
        long key = c2me$key(column);
        long value = c2me$encode(cir.getReturnValueI());
        levels.set(c2me$slot(key), key | value);
    }
}
