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

package com.ishland.c2me.rewrites.chunksystem.common.quirks;

import com.ishland.c2me.base.mixin.access.IFlowableFluid;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.tags.BlockTags;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelReader;

public class FlowableFluidUtils {

    public static final ThreadLocal<Boolean> shouldntFlow = new ThreadLocal<>();
    public static final ThreadLocal<Boolean> hadFlown = new ThreadLocal<>();

    public static boolean needsPostProcessing(LevelReader world, BlockPos pos, BlockState blockState, FluidState fluidState) {
        if (!fluidState.isStill()) {
            return true;
        }
        if (fluidState.isEmpty()) {
            return false;
        }
        return canFormBubbleColumn(world, pos, blockState, fluidState) || canFlowNormally(world, pos, blockState, fluidState);
    }

    private static boolean canFormBubbleColumn(LevelReader world, BlockPos pos, BlockState blockState, FluidState fluidState) {
        // not needed for 1.21.11 and below
        return false;
    }

    private static boolean canFlowNormally(LevelReader world, BlockPos pos, BlockState blockState, FluidState fluidState) {
        BlockPos belowPos = pos.down();
        BlockState belowBlockState = world.getBlockState(belowPos);
        FluidState belowFluidState = world.getFluidState(belowPos);
        // very rough filtering
        if (canFlowThrough1_21_5((FlowingFluid) fluidState.getFluid(), world, pos, blockState, Direction.DOWN, belowPos, belowBlockState, belowFluidState)) {
            FluidState fluidState3 = getUpdatedState(((FlowingFluid) fluidState.getFluid()), world, belowPos, belowBlockState);
            if (fluidState3 == null) {
                return true; // shortcut
            }
            Fluid fluid = fluidState3.getFluid();
            if (belowFluidState.canBeReplacedWith(world, belowPos, fluid, Direction.DOWN) && canFillWithFluid1_21_5(world, belowPos, belowBlockState, fluid)) {
                return true;
            }
        }
        if (canSpreadToSidesNormally(world, pos, blockState, fluidState)) { // fluid always still when reached here
            return true;
        }

        return false;
    }

    private static boolean canSpreadToSidesNormally(LevelReader world, BlockPos pos, BlockState blockState, FluidState fluidState) {
        int nextFluidLevel = fluidState.getLevel() - ((IFlowableFluid) fluidState.getFluid()).invokeGetLevelDecreasePerBlock(world);
        if (fluidState.get(FlowingFluid.FALLING)) {
            nextFluidLevel = 7;
        }
        if (nextFluidLevel > 0) {
            // getSpread
//            int i = 1000;
//            Map<Direction, FluidState> map = Maps.newEnumMap(Direction.class);
//            SpreadCache spreadCache = null;

            for (Direction direction : Direction.Type.HORIZONTAL) {
                BlockPos offsetPos = pos.offset(direction);
                BlockState offsetBlockState = world.getBlockState(offsetPos);
                FluidState offsetFluidState = offsetBlockState.getFluidState();
                if (canFlowThrough1_21_5((FlowingFluid) fluidState.getFluid(), world, pos, blockState, direction, offsetPos, offsetBlockState, offsetFluidState)) {
//                    FluidState fluidState2 = getUpdatedState((FlowingFluid) fluidState.getFluid(), world, offsetPos, offsetBlockState);
//                    if (fluidState2 == null) {
//                        return true; // shortcut
//                    }
//                    if (canFillWithFluid1_21_5(world, offsetPos, offsetBlockState, fluidState2.getFluid())) {
//                        return true; // shortcut
//                    }
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean canFlowThrough1_21_5(FlowingFluid receiver, BlockGetter world, BlockPos pos, BlockState state, Direction face, BlockPos fromPos, BlockState fromState, FluidState fluidState) {
        return !((IFlowableFluid) receiver).invokeIsMatchingAndStill(fluidState) &&
                canFillShort(fromState) &&
                ((IFlowableFluid) receiver).invokeReceivesFlow(face, world, pos, state, fromPos, fromState);
    }

    private static boolean canFill(BlockGetter world, BlockPos pos, BlockState state, Fluid fluid) {
        return canFillShort(state) && canFillWithFluid1_21_5(world, pos, state, fluid);
    }

    private static boolean canFillWithFluid1_21_5(BlockGetter world, BlockPos pos, BlockState state, Fluid fluid) {
        return state.getBlock() instanceof LiquidBlockContainer fluidFillable ? fluidFillable.canFillWithFluid(null, world, pos, state, fluid) : true;
    }

    private static boolean canFlowDownTo(FlowingFluid receiver, BlockGetter world, BlockPos pos, BlockState state, BlockPos fromPos, BlockState fromState) {
        if (!((IFlowableFluid) receiver).invokeReceivesFlow(Direction.DOWN, world, pos, state, fromPos, fromState)) {
            return false;
        } else {
            return fromState.getFluidState().getFluid().matchesType(receiver) ? true : canFill(world, fromPos, fromState, receiver.getFlowing());
        }
    }

    private static boolean canFillShort(BlockState state) {
        Block block = state.getBlock();
        if (block instanceof LiquidBlockContainer) {
            return true; // shortcut
        } else if (!(block instanceof DoorBlock)
                && !state.isIn(BlockTags.SIGNS)
                && !state.isOf(Blocks.LADDER)
                && !state.isOf(Blocks.SUGAR_CANE)
                && !state.isOf(Blocks.BUBBLE_COLUMN)) {
            return !state.isOf(Blocks.NETHER_PORTAL) &&
                    !state.isOf(Blocks.END_PORTAL) &&
                    !state.isOf(Blocks.END_GATEWAY) &&
                    !state.isOf(Blocks.STRUCTURE_VOID)
                    ? !state.blocksMovement()
                    : false;
        } else {
            return false;
        }
    }

    private static FluidState getUpdatedState(FlowingFluid receiver, LevelReader world, BlockPos pos, BlockState state) {
        int i = 0;
        int j = 0;
        BlockPos.Mutable mutable = new BlockPos.Mutable();

        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos blockPos = mutable.set(pos, direction);
            BlockState blockState = world.getBlockState(blockPos);
            FluidState fluidState = blockState.getFluidState();
            if (fluidState.getFluid().matchesType(receiver) && ((IFlowableFluid) receiver).invokeReceivesFlow(direction, world, pos, state, blockPos, blockState)) {
                if (fluidState.isStill()) {
                    j++;
                }

                i = Math.max(i, fluidState.getLevel());
            }
        }

        if (j >= 2) {
            return null; // to not filter this
        }

        BlockPos blockPos2 = mutable.set(pos, Direction.UP);
        BlockState blockState3 = world.getBlockState(blockPos2);
        FluidState fluidState3 = blockState3.getFluidState();
        if (!fluidState3.isEmpty() && fluidState3.getFluid().matchesType(receiver) && ((IFlowableFluid) receiver).invokeReceivesFlow(Direction.UP, world, pos, state, blockPos2, blockState3)) {
            return receiver.getFlowing(8, true);
        } else {
            int k = i - ((IFlowableFluid) receiver).invokeGetLevelDecreasePerBlock(world);
            return k <= 0 ? Fluids.EMPTY.getDefaultState() : receiver.getFlowing(k, false);
        }
    }

}
