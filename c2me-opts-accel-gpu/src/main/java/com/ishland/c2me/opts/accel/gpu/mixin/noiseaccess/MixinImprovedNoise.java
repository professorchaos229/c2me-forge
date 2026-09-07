package com.ishland.c2me.opts.accel.gpu.mixin.noiseaccess;

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;

/**
 * Exposes the sampler internals the OpenCL kernel generator needs.
 * See {@link INoiseInternals} for why this is a duck interface rather than reflection or
 * {@code @Accessor}.
 */
@Mixin(ImprovedNoise.class)
public abstract class MixinImprovedNoise implements INoiseInternals.ImprovedNoiseAccess {
    @Shadow @Final private byte[] p;

    @Override public byte[] c2me$p() { return this.p; }
}
