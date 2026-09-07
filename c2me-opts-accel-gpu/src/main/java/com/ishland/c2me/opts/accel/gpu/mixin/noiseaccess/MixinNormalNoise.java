package com.ishland.c2me.opts.accel.gpu.mixin.noiseaccess;

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/**
 * Exposes the sampler internals the OpenCL kernel generator needs.
 * See {@link INoiseInternals} for why this is a duck interface rather than reflection or
 * {@code @Accessor}.
 */
@Mixin(NormalNoise.class)
public abstract class MixinNormalNoise implements INoiseInternals.NormalNoiseAccess {
    @Shadow @Final private PerlinNoise first;
    @Shadow @Final private PerlinNoise second;
    @Shadow @Final private double valueFactor;

    @Override public PerlinNoise c2me$first() { return this.first; }
    @Override public PerlinNoise c2me$second() { return this.second; }
    @Override public double c2me$valueFactor() { return this.valueFactor; }
}
