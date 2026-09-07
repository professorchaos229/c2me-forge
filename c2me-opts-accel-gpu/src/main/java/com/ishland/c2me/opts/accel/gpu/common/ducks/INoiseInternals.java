package com.ishland.c2me.opts.accel.gpu.common.ducks;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;

/**
 * The parts of Minecraft's noise samplers the kernel generator has to serialise to the device.
 *
 * <h2>Why these exist</h2>
 *
 * <p>The generator used to read the fields reflectively by their Mojang names. That works in a
 * development run and cannot work anywhere else: reobf renames them and reflection by name does
 * not follow. Nothing warned -- the module compiled, loaded, selected a device, and then threw the
 * first time it was handed a real world's density graph on an SRG-named server:
 *
 * <pre>
 * IllegalStateException: No field first on class net.minecraft.world.level.levelgen.synth.NormalNoise
 * </pre>
 *
 * which surfaced as "the device could not run the benchmark kernel" -- a sentence about hardware
 * that had nothing to do with hardware. The GPU path had therefore never worked outside a
 * development run, quite apart from any question about batch sizes.
 *
 * <h2>Why duck interfaces and not accessors</h2>
 *
 * <p>Two other shapes were tried first. An access transformer is the natural fit, but adding these
 * fields changes c2me-base's AT hash and ForgeGradle would not regenerate the access-transformed
 * Minecraft artifact for the new one, with or without {@code --refresh-dependencies}.
 * {@code @Accessor} interfaces are the next obvious answer and cannot be used either: any class
 * named in a mixin config is refused a direct classload, so casting to one throws
 * {@code IllegalClassLoadError: ... cannot be referenced directly} -- nested or top-level, it made
 * no difference.
 *
 * <p>A plain interface is not a mixin, so it can be referenced freely; the mixin implements it on
 * the target and reads the fields through {@code @Shadow}, which the annotation processor remaps
 * properly. It is the pattern c2me-opts-dfc already uses for {@code IFastCacheLike}.
 *
 * <p>Read once per distinct sampler when a kernel is generated, never per position.
 */
public final class INoiseInternals {

    private INoiseInternals() {
    }

    public interface NormalNoiseAccess {
        PerlinNoise c2me$first();

        PerlinNoise c2me$second();

        double c2me$valueFactor();
    }

    public interface PerlinNoiseAccess {
        ImprovedNoise[] c2me$noiseLevels();

        DoubleList c2me$amplitudes();

        double c2me$lowestFreqInputFactor();

        double c2me$lowestFreqValueFactor();
    }

    public interface ImprovedNoiseAccess {
        byte[] c2me$p();
    }

    public interface SimplexNoiseAccess {
        int[] c2me$simplexP();
    }

    public interface BlendedNoiseAccess {
        PerlinNoise c2me$minLimitNoise();

        PerlinNoise c2me$maxLimitNoise();

        PerlinNoise c2me$mainNoise();

        double c2me$xzMultiplier();

        double c2me$yMultiplier();

        double c2me$xzFactor();

        double c2me$yFactor();

        double c2me$smearScaleMultiplier();
    }

    public interface EndIslandAccess {
        SimplexNoise c2me$islandNoise();
    }
}
