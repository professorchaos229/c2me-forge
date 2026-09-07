/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2026 Sebastian Frenz
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package com.ishland.c2me.opts.accel.gpu.mixin.access.surface;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceSystem")
public interface ISurfaceSystemAccess {

    @Accessor("surfaceNoise")
    NormalNoise c2me$surfaceNoise();

    @Accessor("surfaceSecondaryNoise")
    NormalNoise c2me$surfaceSecondaryNoise();

    @Accessor("clayBandsOffsetNoise")
    NormalNoise c2me$clayBandsOffsetNoise();

    @Accessor("clayBands")
    BlockState[] c2me$clayBands();

    @Accessor("noiseRandom")
    PositionalRandomFactory c2me$noiseRandom();

    @Accessor("defaultBlock")
    BlockState c2me$defaultBlock();

    @Accessor("seaLevel")
    int c2me$seaLevel();

    @Accessor("badlandsSurfaceNoise")
    NormalNoise c2me$badlandsSurfaceNoise();

    @Accessor("badlandsPillarNoise")
    NormalNoise c2me$badlandsPillarNoise();

    @Accessor("badlandsPillarRoofNoise")
    NormalNoise c2me$badlandsPillarRoofNoise();

    @Accessor("icebergSurfaceNoise")
    NormalNoise c2me$icebergSurfaceNoise();

    @Accessor("icebergPillarNoise")
    NormalNoise c2me$icebergPillarNoise();

    @Accessor("icebergPillarRoofNoise")
    NormalNoise c2me$icebergPillarRoofNoise();
}
