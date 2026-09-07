package com.ishland.c2me.rewrites.chunksystem.mixin.debug;

import com.ishland.c2me.rewrites.chunksystem.common.statuses.StepTiming;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * How much of structure placement is terrain sampling, when step timing is on.
 *
 * <p>The phase split put 56% of structure_starts -- 22.5% of all generation -- in structure
 * assembly attempts that are then rejected, at ~6 ms each. A rejection costing as much as a
 * success means the work is not being abandoned on a cheap test, and the suspect was terrain
 * sampling: a structure has to find the ground before it can decide it does not belong there,
 * and finding the ground samples a density column. If that were the bulk of it, structure_starts
 * would be density evaluation under another name, and the share of generation a GPU could
 * address would be far larger than the {@code noise} step alone.
 *
 * <h2>What it measured, and what it did not</h2>
 *
 * <p>1.11 s over <b>108 calls</b>, against 32486 attempts. So vanilla's shared height helpers
 * ({@code onTopOfChunkCenter}, {@code getCornerHeights}) are very nearly unused by this pack, and
 * they are not where the 6 ms goes.
 *
 * <p>That is a real result but a narrow one: it rules these call sites out, it does not account
 * for the rest. The pack's structures are jigsaw structures that reach the generator through
 * their own code, and a wrap on one caller cannot see the others.
 *
 * <p>Catching every caller means wrapping the generator's own method, and that could not be made
 * to work here. {@code @WrapMethod} on {@code ChunkGenerator.getFirstOccupiedHeight} cannot be
 * spelled: with a bare name the annotation processor emits no refmap entry, so the literal string
 * is looked up against an SRG-named runtime and finds nothing; adding the descriptor makes the
 * processor resolve it, but it writes the refmap key as the bare name, so the annotation string
 * and the key then disagree and the lookup misses again. Dropping a level to
 * {@code NoiseBasedChunkGenerator.iterateNoiseColumn} as an {@code @At("INVOKE")} target -- the
 * spelling that does remap reliably -- scanned all 29 methods of that class and matched none, so
 * something in this pack has replaced the callers. Attributing the remaining cost needs a
 * different mechanism than a call-site wrap.
 */
@Mixin(Structure.class)
public class MixinStructureHeightTiming {

    @WrapOperation(method = "*", require = 1,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkGenerator;getFirstOccupiedHeight(IILnet/minecraft/world/level/levelgen/Heightmap$Types;Lnet/minecraft/world/level/LevelHeightAccessor;Lnet/minecraft/world/level/levelgen/RandomState;)I"))
    private static int c2me$timeHeightSampling(
            ChunkGenerator generator, int x, int z, Heightmap.Types type,
            LevelHeightAccessor level, RandomState randomState, Operation<Integer> original) {
        if (!StepTiming.ENABLED) return original.call(generator, x, z, type, level, randomState);
        long began = System.nanoTime();
        try {
            return original.call(generator, x, z, type, level, randomState);
        } finally {
            // Nested inside the generate phases, so the name says so: the phase percentages are
            // shares of their sum, and this one is counted twice by construction.
            StepTiming.recordPhase("(nested) height sampling", System.nanoTime() - began);
        }
    }
}
