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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.feature_sculk;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.MultifaceSpreader;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Collection;
import java.util.Optional;

/**
 * The multiface spreader's direction walks as loops.
 *
 * <p>Sculk veins, glow lichen and the sculk patch feature spread through this class, and every
 * spread builds a stream over the six directions -- sometimes shuffled first -- to find the
 * first that works or to count them. The streams are lazy and short-circuit, so a loop in the
 * same order with the same early exit makes the same calls with the same side effects and the
 * same random draws: the shuffle is taken before the walk in both. Only the stream machinery
 * goes, which on a pack with deep dark was a quarter of the sculk patch feature's time.
 */
@Mixin(MultifaceSpreader.class)
public abstract class MixinMultifaceSpreader {

    @Shadow @Final private MultifaceSpreader.SpreadConfig config;

    @Shadow
    public abstract Optional<MultifaceSpreader.SpreadPos> getSpreadFromFaceTowardDirection(
            BlockState state, BlockGetter getter, BlockPos pos, Direction face, Direction direction,
            MultifaceSpreader.SpreadPredicate predicate);

    @Shadow
    public abstract Optional<MultifaceSpreader.SpreadPos> spreadFromFaceTowardDirection(
            BlockState state, LevelAccessor level, BlockPos pos, Direction face, Direction direction, boolean mark);

    /**
     * @author c2me
     * @reason the stream's anyMatch as a loop, same order and exit
     */
    @Overwrite
    public boolean canSpreadInAnyDirection(BlockState state, BlockGetter getter, BlockPos pos, Direction face) {
        for (Direction direction : Direction.values()) {
            if (this.getSpreadFromFaceTowardDirection(state, getter, pos, face, direction, this.config::canSpreadInto).isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * @author c2me
     * @reason the shuffled stream's filter, map and findFirst as a loop, same order and exit
     */
    @Overwrite
    public Optional<MultifaceSpreader.SpreadPos> spreadFromRandomFaceTowardRandomDirection(
            BlockState state, LevelAccessor level, BlockPos pos, RandomSource random) {
        Collection<Direction> faces = Direction.allShuffled(random);
        for (Direction face : faces) {
            if (!this.config.canSpreadFrom(state, face)) continue;
            Optional<MultifaceSpreader.SpreadPos> spread =
                    this.spreadFromFaceTowardRandomDirection(state, level, pos, face, random, false);
            if (spread.isPresent()) return spread;
        }
        return Optional.empty();
    }

    /**
     * @author c2me
     * @reason the stream's filter, map and sum as a loop
     */
    @Overwrite
    public long spreadAll(BlockState state, LevelAccessor level, BlockPos pos, boolean mark) {
        long total = 0L;
        for (Direction face : Direction.values()) {
            if (!this.config.canSpreadFrom(state, face)) continue;
            total += this.c2me$spreadFromFaceTowardAllDirections(state, level, pos, face, mark);
        }
        return total;
    }

    /**
     * @author c2me
     * @reason the shuffled stream's map and findFirst as a loop, same order and exit
     */
    @Overwrite
    public Optional<MultifaceSpreader.SpreadPos> spreadFromFaceTowardRandomDirection(
            BlockState state, LevelAccessor level, BlockPos pos, Direction face, RandomSource random, boolean mark) {
        Collection<Direction> directions = Direction.allShuffled(random);
        for (Direction direction : directions) {
            Optional<MultifaceSpreader.SpreadPos> spread =
                    this.spreadFromFaceTowardDirection(state, level, pos, face, direction, mark);
            if (spread.isPresent()) return spread;
        }
        return Optional.empty();
    }

    /**
     * @author c2me
     * @reason the stream's map, filter and count as a loop
     */
    @Overwrite
    private long spreadFromFaceTowardAllDirections(BlockState state, LevelAccessor level, BlockPos pos, Direction face, boolean mark) {
        return this.c2me$spreadFromFaceTowardAllDirections(state, level, pos, face, mark);
    }

    private long c2me$spreadFromFaceTowardAllDirections(BlockState state, LevelAccessor level, BlockPos pos, Direction face, boolean mark) {
        long count = 0L;
        for (Direction direction : Direction.values()) {
            if (this.spreadFromFaceTowardDirection(state, level, pos, face, direction, mark).isPresent()) count++;
        }
        return count;
    }
}
