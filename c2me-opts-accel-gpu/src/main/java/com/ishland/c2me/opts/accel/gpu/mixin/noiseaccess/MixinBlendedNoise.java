package com.ishland.c2me.opts.accel.gpu.mixin.noiseaccess;

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/**
 * Exposes the sampler internals the OpenCL kernel generator needs.
 * See {@link INoiseInternals} for why this is a duck interface rather than reflection or
 * {@code @Accessor}.
 */
@Mixin(BlendedNoise.class)
public abstract class MixinBlendedNoise implements INoiseInternals.BlendedNoiseAccess {
    @Shadow @Final private PerlinNoise minLimitNoise;
    @Shadow @Final private PerlinNoise maxLimitNoise;
    @Shadow @Final private PerlinNoise mainNoise;
    @Shadow @Final private double xzMultiplier;
    @Shadow @Final private double yMultiplier;
    @Shadow @Final private double xzFactor;
    @Shadow @Final private double yFactor;
    @Shadow @Final private double smearScaleMultiplier;

    @Override public PerlinNoise c2me$minLimitNoise() { return this.minLimitNoise; }
    @Override public PerlinNoise c2me$maxLimitNoise() { return this.maxLimitNoise; }
    @Override public PerlinNoise c2me$mainNoise() { return this.mainNoise; }
    @Override public double c2me$xzMultiplier() { return this.xzMultiplier; }
    @Override public double c2me$yMultiplier() { return this.yMultiplier; }
    @Override public double c2me$xzFactor() { return this.xzFactor; }
    @Override public double c2me$yFactor() { return this.yFactor; }
    @Override public double c2me$smearScaleMultiplier() { return this.smearScaleMultiplier; }
}
