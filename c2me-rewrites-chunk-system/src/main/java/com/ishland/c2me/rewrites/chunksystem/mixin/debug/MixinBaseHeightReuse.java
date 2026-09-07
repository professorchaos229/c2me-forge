package com.ishland.c2me.rewrites.chunksystem.mixin.debug;

import com.ishland.c2me.rewrites.chunksystem.common.statuses.StepTiming;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import org.apache.commons.lang3.mutable.MutableObject;

import java.util.OptionalInt;
import java.util.function.Predicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts how often terrain-height queries repeat, to decide whether caching them is worth building.
 *
 * <p>Profiling a 1024-chunk run put <b>26.6% of all worker CPU</b> under {@code getBaseHeight}
 * called from structure placement. It is not obviously wasteful work: finding the ground means
 * walking a density column and computing each block's state, and because the height predicate is
 * "is this opaque", the aquifer has to run too -- water is not opaque, so its fluid computation
 * changes the answer. 82% of the noise sampling under {@code createStructures} is inside
 * {@code Aquifer.computeFluid} for exactly that reason.
 *
 * <p>So the work cannot be skipped. It can only be *reused*, and only if it repeats:
 * {@code getBaseHeight} is a pure function of x, z, heightmap type and world seed, which makes a
 * memo parity-exact by construction. Whether a memo pays is a different question, and it is a fact
 * about how this pack's structures pick their positions rather than something to reason out --
 * vanilla's {@code onTopOfChunkCenter} asks about the chunk centre, so every structure set testing
 * the same chunk would hit, whereas anything sampling scattered positions would not.
 *
 * <p>Measuring first, because the last optimisation in this area was built on an unchecked premise
 * and recovered nothing (see {@code docs/structure-starts-cost.md}). This adds a counter and
 * changes no behaviour; the modelled window is deliberately small so the number describes a cache
 * someone would really build.
 *
 * <p>It answered 61.3%, the cache was built on the strength of it
 * ({@code c2me-opts-worldgen-vanilla}'s {@code height_cache}, which cut structure_starts by 59%),
 * and this stays because the same question has to be re-asked on any pack whose structures pick
 * positions differently -- a low hit rate here is the signal that the cache is not earning its
 * capacity.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public class MixinBaseHeightReuse {

    // iterateNoiseColumn rather than getBaseHeight, which getBaseHeight delegates to immediately
    // and which is where the column walk actually happens. Not a free choice: the annotation
    // processor emits no refmap entry for a bare public method name -- getBaseHeight and
    // getFirstOccupiedHeight both failed that way -- while protected and private ones resolve.
    @Inject(method = "iterateNoiseColumn", at = @At("HEAD"))
    private void c2me$countHeightQuery(LevelHeightAccessor level, RandomState randomState,
                                       int x, int z, MutableObject<NoiseColumn> column,
                                       Predicate<BlockState> predicate,
                                       CallbackInfoReturnable<OptionalInt> cir) {
        if (!StepTiming.ENABLED) return;
        // Block coordinates, mixed with the predicate's identity so two heightmap types asking
        // about one column are not counted as the same query.
        long key = ((long) x << 34) ^ ((long) z << 4)
                ^ (predicate == null ? 0 : System.identityHashCode(predicate));
        StepTiming.recordHeightQuery(key);
    }
}
