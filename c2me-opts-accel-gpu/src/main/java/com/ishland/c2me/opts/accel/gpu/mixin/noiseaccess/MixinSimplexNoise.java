package com.ishland.c2me.opts.accel.gpu.mixin.noiseaccess;

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;

/**
 * Exposes the sampler internals the OpenCL kernel generator needs.
 * See {@link INoiseInternals} for why this is a duck interface rather than reflection or
 * {@code @Accessor}.
 */
@Mixin(SimplexNoise.class)
public abstract class MixinSimplexNoise implements INoiseInternals.SimplexNoiseAccess {
    @Shadow @Final private int[] p;

    // Named differently from ImprovedNoise's accessor: both classes have a field called p, and a
    // single method name on two interfaces one object could implement would clash.
    @Override public int[] c2me$simplexP() { return this.p; }
}
