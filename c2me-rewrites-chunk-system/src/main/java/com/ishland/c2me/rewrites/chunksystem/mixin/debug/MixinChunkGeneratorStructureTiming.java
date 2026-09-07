package com.ishland.c2me.rewrites.chunksystem.mixin.debug;

import com.ishland.c2me.rewrites.chunksystem.common.statuses.StepTiming;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Splits {@code createStructures} into its parts, when step timing is on.
 *
 * <p>The step-level table said structure_starts is 48.6% of generation on a heavily modded pack
 * -- by some distance the largest cost -- but that number does not say what to do about it.
 * Vanilla walks every registered structure set for every chunk, and the pack has 238 of them
 * against vanilla's ~40. Per structure set, in this order:
 *
 * <ol>
 *   <li>the <b>pre-check loop</b> asks the chunk for an existing start once per structure in the
 *       set, and returns early if one is already there;</li>
 *   <li>the <b>placement test</b> decides whether this chunk is a candidate at all -- cheap RNG
 *       for most sets, a neighbourhood scan for any set with an exclusion zone;</li>
 *   <li>whatever passes both is <b>generated</b>: biome validation and jigsaw assembly.</li>
 * </ol>
 *
 * <p>Those have entirely different answers -- reordering, caching, and nothing respectively. The
 * ordering is the interesting part: step 1 runs for all 238 sets on every chunk, before step 2
 * has established that any of them could be here.
 *
 * <h2>Why {@code method = "*"}</h2>
 *
 * <p>The whole body of {@code createStructures} is a lambda handed to
 * {@code possibleStructureSets().forEach(...)}, so {@code method = "createStructures"} scans a
 * method containing none of these calls -- it fails with "0/1 succeeded, scanned 1 target".
 * Naming the lambda instead does not work either: synthetic lambda names differ between the
 * Mojang-named development build and the SRG-named production one, and a refmap cannot bridge
 * that. Matching every method and letting the {@code @At} target select is the shape that holds
 * in both, as with the other lambda-targeted mixins in this module.
 *
 * <p>The cost is precision: {@code getStartForStructure} is called from three places in this
 * class. {@link StepTiming} keys phases by the step running on the thread, which separates the
 * structure_references caller and the {@code /locate} caller; {@code fetchReferences} is the one
 * that lands in the same step as the pre-check loop, so it sets a flag and takes its own line.
 *
 * <p>Everything is behind {@code -Dc2me.debug.stepTiming}, and the operations are called exactly
 * as before either way.
 */
@Mixin(ChunkGenerator.class)
public class MixinChunkGeneratorStructureTiming {

    /** Cached so the hot path does not build the same name string 878407 times. */
    private static final java.util.Map<Class<?>, String> c2me$placementNames =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String c2me$placementName(StructurePlacement placement) {
        return c2me$placementNames.computeIfAbsent(placement.getClass(), Class::getName);
    }

    /** Set while inside fetchReferences, so its lookup is not counted as a pre-check. */
    private static final ThreadLocal<Boolean> c2me$inFetchReferences =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    @WrapOperation(method = "*", require = 1,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/StructureManager;getStartForStructure(Lnet/minecraft/core/SectionPos;Lnet/minecraft/world/level/levelgen/structure/Structure;Lnet/minecraft/world/level/chunk/StructureAccess;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"))
    private StructureStart c2me$timeExistingStartLookup(
            StructureManager manager, SectionPos pos, Structure structure,
            StructureAccess chunk, Operation<StructureStart> original) {
        if (!StepTiming.ENABLED) return original.call(manager, pos, structure, chunk);
        long began = System.nanoTime();
        try {
            return original.call(manager, pos, structure, chunk);
        } finally {
            StepTiming.recordPhase(
                    c2me$inFetchReferences.get() ? "fetchReferences lookup" : "start pre-check",
                    System.nanoTime() - began);
        }
    }

    @WrapOperation(method = "*", require = 1,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/structure/placement/StructurePlacement;isStructureChunk(Lnet/minecraft/world/level/chunk/ChunkGeneratorStructureState;II)Z"))
    private boolean c2me$timePlacementCheck(
            StructurePlacement placement, ChunkGeneratorStructureState state, int x, int z,
            Operation<Boolean> original) {
        if (!StepTiming.ENABLED) return original.call(placement, state, x, z);
        long began = System.nanoTime();
        try {
            return original.call(placement, state, x, z);
        } finally {
            // Broken down by placement class. The aggregate said 33us per call across 878407
            // calls, which is far more than a random-spread check can cost -- it draws two ints
            // from a freshly seeded generator -- so the average has to be carried by a minority
            // of calls landing somewhere else. This pack registers four modded placement types
            // alongside vanilla's two, and a per-class split says which of them it is rather
            // than leaving it to inference.
            StepTiming.recordPhase(
                    "placement check: " + c2me$placementName(placement),
                    System.nanoTime() - began);
        }
    }

    @WrapMethod(method = "fetchReferences")
    private static int c2me$markFetchReferences(
            StructureManager manager, ChunkAccess chunk, SectionPos pos, Structure structure,
            Operation<Integer> original) {
        if (!StepTiming.ENABLED) return original.call(manager, chunk, pos, structure);
        c2me$inFetchReferences.set(Boolean.TRUE);
        try {
            return original.call(manager, chunk, pos, structure);
        } finally {
            c2me$inFetchReferences.set(Boolean.FALSE);
        }
    }

    /**
     * Time generating the structures that pass both checks, split by whether one landed.
     *
     * <p>The split is the whole point. The first measurement put 88.3% of structure_starts here,
     * 32486 calls at 6.4 ms each on a 5389-chunk sample -- about six attempts per chunk. Vanilla
     * spends essentially all of that inside {@code structure.generate}, which assembles a jigsaw
     * before finding out whether the result is valid, and returns false when it is not. So the
     * same 6.4 ms is either a structure that exists or one that was assembled and thrown away,
     * and those have opposite conclusions: real work to leave alone, or work to avoid.
     *
     * <p>Includes its own fetchReferences lookup, which is on its own line above -- subtract it
     * for the exclusive figure. Not made disjoint here because nesting a subtraction inside a
     * debug timer is a good way to end up measuring the timer.
     */
    @WrapMethod(method = "tryGenerateStructure")
    private boolean c2me$timeStructureGeneration(
            StructureSet.StructureSelectionEntry entry, StructureManager manager,
            RegistryAccess registries, RandomState randomState,
            StructureTemplateManager templates, long seed, ChunkAccess chunk, ChunkPos chunkPos,
            SectionPos sectionPos, Operation<Boolean> original) {
        if (!StepTiming.ENABLED) {
            return original.call(entry, manager, registries, randomState, templates, seed, chunk,
                    chunkPos, sectionPos);
        }
        long began = System.nanoTime();
        boolean placed = false;
        try {
            placed = original.call(entry, manager, registries, randomState, templates, seed, chunk,
                    chunkPos, sectionPos);
            return placed;
        } finally {
            StepTiming.recordPhase(
                    placed ? "generate: placed" : "generate: rejected",
                    System.nanoTime() - began);
        }
    }
}
