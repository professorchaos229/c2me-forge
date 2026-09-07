package com.ishland.c2me.opts.accel.gpu.mixin.noiseaccess;

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/**
 * Exposes the sampler internals the OpenCL kernel generator needs.
 * See {@link INoiseInternals} for why this is a duck interface rather than reflection or
 * {@code @Accessor}.
 */
@Mixin(PerlinNoise.class)
public abstract class MixinPerlinNoise implements INoiseInternals.PerlinNoiseAccess {
    @Shadow @Final private ImprovedNoise[] noiseLevels;
    @Shadow @Final private DoubleList amplitudes;
    @Shadow @Final private double lowestFreqInputFactor;
    @Shadow @Final private double lowestFreqValueFactor;

    @Override public ImprovedNoise[] c2me$noiseLevels() { return this.noiseLevels; }
    @Override public DoubleList c2me$amplitudes() { return this.amplitudes; }
    @Override public double c2me$lowestFreqInputFactor() { return this.lowestFreqInputFactor; }
    @Override public double c2me$lowestFreqValueFactor() { return this.lowestFreqValueFactor; }
}
