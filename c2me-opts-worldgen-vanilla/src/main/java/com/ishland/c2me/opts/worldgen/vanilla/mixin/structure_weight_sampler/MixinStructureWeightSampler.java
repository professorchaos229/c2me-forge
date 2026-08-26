/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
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

package com.ishland.c2me.opts.worldgen.vanilla.mixin.structure_weight_sampler;

import com.google.common.collect.Iterators;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

@Mixin(Beardifier.class)
public abstract class MixinStructureWeightSampler {

    @Shadow @Final private ObjectListIterator<Beardifier.Rigid> pieceIterator;

    @Shadow @Final private ObjectListIterator<JigsawJunction> junctionIterator;

    @Shadow
    private static double getBeardContribution(int x, int y, int z, int yy) {
        throw new AbstractMethodError();
    }

    @Unique
    private Beardifier.Rigid[] c2me$pieceArray;

    @Unique
    private JigsawJunction[] c2me$junctionArray;

    @Unique
    private void c2me$initArrays() {
        this.c2me$pieceArray = Iterators.toArray(this.pieceIterator, Beardifier.Rigid.class);
        this.pieceIterator.back(Integer.MAX_VALUE);
        this.c2me$junctionArray = Iterators.toArray(this.junctionIterator, JigsawJunction.class);
        this.junctionIterator.back(Integer.MAX_VALUE);
    }

    /**
     * @author ishland
     * @reason optimize impl
     */
    @Overwrite
    public double compute(DensityFunction.FunctionContext pos) {
        int x = pos.blockX();
        int y = pos.blockY();
        int z = pos.blockZ();

        if (this.c2me$pieceArray == null || this.c2me$junctionArray == null) {
            this.c2me$initArrays();
        }
        double d = 0.0;


        for (Beardifier.Rigid piece : this.c2me$pieceArray) {
            BoundingBox blockBox = piece.box();
            int m = Math.max(0, Math.max(blockBox.minX() - x, x - blockBox.maxX()));
            int n = Math.max(0, Math.max(blockBox.minZ() - z, z - blockBox.maxZ()));
            int o = blockBox.minY() + piece.groundLevelDelta();
            int p = y - o;

            // 2 switch statements merged, matching 1.20.1's Beardifier.compute.
            //
            // Two differences from upstream, both in vanilla rather than here. 1.20.1's
            // getBuryContribution takes ints and halves the middle argument itself, so the
            // caller passes p where 1.21 passes p / 2.0 -- writing it 1.21's way would halve
            // it twice and flatten every buried structure. And TerrainAdjustment has no
            // ENCAPSULATE before 1.20.2, so that case cannot be written at all.
            d += switch (piece.terrainAdjustment()) {
                case NONE -> 0.0;
                case BURY -> getBuryContribution(m, p, n);
                case BEARD_THIN -> getBeardContribution(m, p, n, p) * 0.8;
                case BEARD_BOX -> getBeardContribution(m, Math.max(0, Math.max(o - y, y - blockBox.maxY())), n, p) * 0.8;
            };
        }

        for (JigsawJunction jigsawJunction : this.c2me$junctionArray) {
            int r = x - jigsawJunction.getSourceX();
            int l = y - jigsawJunction.getSourceGroundY();
            int m = z - jigsawJunction.getSourceZ();
            d += getBeardContribution(r, l, m, l) * 0.4;
        }

        return d;
    }

    /**
     * @author ishland
     * @reason optimize impl
     */
    @Overwrite
    protected static double getBuryContribution(int x, int y, int z) {
        double d = Math.sqrt(x * x + y * y + z * z);
        if (d > 6.0) {
            return 0.0;
        } else {
            return 1.0 - d / 6.0;
        }
    }

}
