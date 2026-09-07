package com.ishland.c2me.opts.accel.gpu.mixin.noiseaccess;

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;

/**
 * Exposes the sampler internals the OpenCL kernel generator needs.
 * See {@link INoiseInternals} for why this is a duck interface rather than reflection or
 * {@code @Accessor}.
 */
@Mixin(DensityFunctions.EndIslandDensityFunction.class)
public abstract class MixinEndIslandDensityFunction implements INoiseInternals.EndIslandAccess {
    @Shadow @Final private SimplexNoise islandNoise;

    @Override public SimplexNoise c2me$islandNoise() { return this.islandNoise; }
}
