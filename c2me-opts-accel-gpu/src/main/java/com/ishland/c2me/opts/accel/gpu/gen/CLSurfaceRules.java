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

package com.ishland.c2me.opts.accel.gpu.gen;

import com.ishland.c2me.opts.accel.gpu.mixin.access.IXoroshiroFactoryAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IBiomeConditionSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IBlockRuleSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.INoiseThresholdConditionSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.INotConditionSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.ISequenceRuleSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IStoneDepthCheckAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.ISurfaceSystemAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.ITestRuleSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IVerticalGradientConditionSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IWaterConditionSourceAccess;
import com.ishland.c2me.opts.accel.gpu.mixin.access.surface.IYConditionSourceAccess;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.CoordinateNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MulNode;
import com.ishland.c2me.opts.dfc.common.ast.noise.GenericShiftedNoiseNode;
import com.ishland.c2me.opts.dfc.common.ast.opto.OptoPasses;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compiles a dimension's surface rule tree into OpenCL.
 *
 * <p>Vanilla interprets the tree per block: a sequence tries its rules in order until one
 * yields a state, a condition rule yields what its rule yields when its condition holds, a
 * block rule yields its state. That structure is exactly nested {@code if} blocks with early
 * returns, so the tree becomes one function, {@code c2me_surface_rule}, whose conditions call
 * the helpers in {@code surface.cl} with the constants the sources carry. Anchors are resolved
 * here, as vanilla resolves them once per chunk from the generation context, which is the same
 * for every chunk of the dimension.
 *
 * <p>The tree's noises become density-function roots -- each noise sampled at (x, 0, z) -- that
 * the fill program emits as its own function; a switch generated here lets the walk sample any
 * of them by index, and only when a condition asks. Block states become a palette of codes,
 * biome lists become numbered sets the host fills in per dimension, and positional randoms are
 * numbered so the walk can seed them from an uploaded table.
 */
public final class CLSurfaceRules {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * Where the surface system's own noises sit in the list: the surface noise, the secondary
     * noise, the clay band offset, then the three badlands and the three iceberg noises of
     * the two biome extensions, each at the scale the extension samples it.
     */
    public static final int NOISE_SURFACE = 0;
    public static final int NOISE_SECONDARY = 1;
    public static final int NOISE_BANDS = 2;
    public static final int NOISE_BADLANDS_SURFACE = 3;
    public static final int NOISE_BADLANDS_PILLAR = 4;
    public static final int NOISE_BADLANDS_PILLAR_ROOF = 5;
    public static final int NOISE_ICEBERG_SURFACE = 6;
    public static final int NOISE_ICEBERG_PILLAR = 7;
    public static final int NOISE_ICEBERG_PILLAR_ROOF = 8;

    /** The biome list's fixed first three entries, which the kernel checks for by index. */
    public static final int BIOME_ERODED_BADLANDS = 0;
    public static final int BIOME_FROZEN_OCEAN = 1;
    public static final int BIOME_DEEP_FROZEN_OCEAN = 2;

    /**
     * What a compile produced.
     *
     * @param defines the surface's preprocessor constants, ahead of {@code surface.cl}
     * @param generated the rule function and the noise switch, after {@code surface.cl}
     * @param noiseRoots one graph per noise, sampled at (x, 0, z), in index order
     * @param biomeSets the biome lists of the tree's biome conditions, in set order
     * @param palette the states the tree can place, by code
     * @param bands the clay bands as palette codes
     * @param seeds the positional randoms' seed halves: slot 0 is left for the biome zoom seed,
     *              then lo, hi per random, the surface system's own random first
     * @param minY the chunk's lowest block, which the walk and the buffers are sized by
     * @param height the chunk's height in blocks
     * @param minGenY the generation context's floor the anchors were resolved against
     * @param genDepth the generation context's depth
     * @param defaultBlock the state the rules replace
     */
    public record Spec(String defines, String generated, List<AstNode> noiseRoots,
                       List<List<ResourceKey<Biome>>> biomeSets, List<BlockState> palette,
                       byte[] bands, long[] seeds, int minY, int height, int minGenY, int genDepth,
                       BlockState defaultBlock) {

        public int noises() {
            return this.noiseRoots.size();
        }

        public int sets() {
            return this.biomeSets.size();
        }

        public int rows() {
            return this.height >> 2;
        }
    }

    /** Thrown for a rule or condition the compiler has no emitter for. */
    public static final class UnsupportedRuleException extends RuntimeException {
        UnsupportedRuleException(String message) {
            super(message);
        }
    }

    private final RandomState randomState;
    private final int minGenY;
    private final int genDepth;
    private final List<NormalNoise> noises = new ArrayList<>();
    private final Map<String, Integer> noiseIndex = new java.util.HashMap<>();
    private final List<AstNode> noiseRoots = new ArrayList<>();
    private final List<PositionalRandomFactory> randoms = new ArrayList<>();
    private final Map<PositionalRandomFactory, Integer> randomIndex = new IdentityHashMap<>();
    private final List<List<ResourceKey<Biome>>> biomeSets = new ArrayList<>();
    private final List<BlockState> palette = new ArrayList<>();
    private final Map<BlockState, Integer> paletteIndex = new IdentityHashMap<>();
    private final StringBuilder rule = new StringBuilder();

    private CLSurfaceRules(RandomState randomState, int minGenY, int genDepth) {
        this.randomState = randomState;
        this.minGenY = minGenY;
        this.genDepth = genDepth;
    }

    /**
     * Compiles the tree.
     *
     * @param minY the chunk's lowest block
     * @param height the chunk's height in blocks
     * @param minGenY the generation context's floor: the larger of the chunk's and the noise
     *                settings' minimum
     * @param genDepth the generation context's depth: the smaller of the two heights
     * @return null when the tree, or a noise or random it needs, cannot be expressed; the log
     *         says what
     */
    public static Spec compile(SurfaceRules.RuleSource root, RandomState randomState,
                               int minY, int height, int minGenY, int genDepth) {
        SurfaceSystem system = randomState.surfaceSystem();
        ISurfaceSystemAccess access = (ISurfaceSystemAccess) system;
        if (!(access.c2me$noiseRandom() instanceof IXoroshiroFactoryAccess)) {
            LOGGER.info("Surface stays on CPU: the surface random is not a Xoroshiro factory");
            return null;
        }
        if (height % 4 != 0 || minY % 4 != 0 || height <= 0) {
            LOGGER.info("Surface stays on CPU: the chunk height is not a whole number of quarts");
            return null;
        }
        CLSurfaceRules compiler = new CLSurfaceRules(randomState, minGenY, genDepth);
        // The three noises the surface system itself samples take the first slots, whether or
        // not the tree uses them, so the kernel can name them by constant.
        compiler.noiseOf(access.c2me$surfaceNoise(), 1.0);
        compiler.noiseOf(access.c2me$surfaceSecondaryNoise(), 1.0);
        compiler.noiseOf(access.c2me$clayBandsOffsetNoise(), 1.0);
        compiler.noiseOf(access.c2me$badlandsSurfaceNoise(), 1.0);
        compiler.noiseOf(access.c2me$badlandsPillarNoise(), 0.2);
        compiler.noiseOf(access.c2me$badlandsPillarRoofNoise(), 0.75);
        compiler.noiseOf(access.c2me$icebergSurfaceNoise(), 1.0);
        compiler.noiseOf(access.c2me$icebergPillarNoise(), 1.28);
        compiler.noiseOf(access.c2me$icebergPillarRoofNoise(), 1.17);
        compiler.randomOf(access.c2me$noiseRandom());
        // The states the extensions place, and the default block the badlands pillars are
        // filled with, have fixed codes.
        BlockState defaultBlock = access.c2me$defaultBlock();
        int defaultCode = compiler.codeOf(defaultBlock);
        int snowCode = compiler.codeOf(Blocks.SNOW_BLOCK.defaultBlockState());
        int packedIceCode = compiler.codeOf(Blocks.PACKED_ICE.defaultBlockState());
        byte[] bands;
        try {
            BlockState[] clay = access.c2me$clayBands();
            bands = new byte[clay.length];
            for (int i = 0; i < clay.length; i++) bands[i] = (byte) compiler.codeOf(clay[i]);
            compiler.emitRule(root, "    ");
        } catch (UnsupportedRuleException e) {
            LOGGER.info("Surface stays on CPU: {}", e.getMessage());
            return null;
        }
        if (bands.length != 192) {
            LOGGER.info("Surface stays on CPU: {} clay bands rather than 192", bands.length);
            return null;
        }
        if (compiler.palette.size() > 250) {
            LOGGER.info("Surface stays on CPU: the tree places {} distinct states", compiler.palette.size());
            return null;
        }
        long[] seeds = new long[1 + compiler.randoms.size() * 2];
        for (int i = 0; i < compiler.randoms.size(); i++) {
            IXoroshiroFactoryAccess factory = (IXoroshiroFactoryAccess) compiler.randoms.get(i);
            seeds[1 + i * 2] = factory.c2me$seedLo();
            seeds[2 + i * 2] = factory.c2me$seedHi();
        }
        int noiseCount = compiler.noises.size();
        String defines = "#define C2ME_FILL_SURFACE 1\n"
                + "#define C2ME_SURF_MIN_Y " + minY + "\n"
                + "#define C2ME_SURF_HEIGHT " + height + "\n"
                + "#define C2ME_SURF_ROWS " + (height >> 2) + "\n"
                + "#define C2ME_SURF_NOISES " + noiseCount + "\n"
                + "#define C2ME_SURF_NOISE_WORDS " + ((noiseCount + 31) / 32) + "\n"
                + "#define C2ME_SURF_NOISE_SURFACE " + NOISE_SURFACE + "\n"
                + "#define C2ME_SURF_NOISE_SECONDARY " + NOISE_SECONDARY + "\n"
                + "#define C2ME_SURF_NOISE_BANDS " + NOISE_BANDS + "\n"
                + "#define C2ME_SURF_ERODED_BADLANDS " + BIOME_ERODED_BADLANDS + "\n"
                + "#define C2ME_SURF_FROZEN_OCEAN " + BIOME_FROZEN_OCEAN + "\n"
                + "#define C2ME_SURF_DEEP_FROZEN_OCEAN " + BIOME_DEEP_FROZEN_OCEAN + "\n"
                + "#define C2ME_SURF_NOISE_BADLANDS_SURFACE " + NOISE_BADLANDS_SURFACE + "\n"
                + "#define C2ME_SURF_NOISE_BADLANDS_PILLAR " + NOISE_BADLANDS_PILLAR + "\n"
                + "#define C2ME_SURF_NOISE_BADLANDS_PILLAR_ROOF " + NOISE_BADLANDS_PILLAR_ROOF + "\n"
                + "#define C2ME_SURF_NOISE_ICEBERG_SURFACE " + NOISE_ICEBERG_SURFACE + "\n"
                + "#define C2ME_SURF_NOISE_ICEBERG_PILLAR " + NOISE_ICEBERG_PILLAR + "\n"
                + "#define C2ME_SURF_NOISE_ICEBERG_PILLAR_ROOF " + NOISE_ICEBERG_PILLAR_ROOF + "\n"
                + "#define C2ME_SURF_SEA_LEVEL " + access.c2me$seaLevel() + "\n"
                + "#define C2ME_SURF_DEFAULT_CODE " + defaultCode + "\n"
                + "#define C2ME_SURF_SNOW_CODE " + snowCode + "\n"
                + "#define C2ME_SURF_PACKED_ICE_CODE " + packedIceCode + "\n"
                + "#define C2ME_SURF_PALETTE " + compiler.palette.size() + "\n";
        // The class of every state the tree can place, for the iceberg extension, which reads
        // the column after the rules have run. surface.cl reads it, so it precedes that file.
        StringBuilder classes = new StringBuilder();
        classes.append("__constant uchar c2me_surface_palette_class[").append(compiler.palette.size()).append("] = {");
        for (int i = 0; i < compiler.palette.size(); i++) {
            BlockState state = compiler.palette.get(i);
            int cls;
            if (state.isAir()) cls = 0;
            else if (state == defaultBlock) cls = 1;
            else if (state.is(Blocks.WATER)) cls = 4;
            else if (!state.getFluidState().isEmpty()) cls = 2;
            else cls = 3;
            classes.append(i == 0 ? "" : ", ").append(cls);
        }
        classes.append("};\n\n");
        defines = defines + classes;
        StringBuilder generated = new StringBuilder();
        generated.append("static C2ME_REAL c2me_surface_sample(c2me_surf_ctx* c, int k) {\n")
                .append("    C2ME_REAL out[1];\n")
                .append("    C2ME_REAL unused[1];\n")
                .append("    unused[0] = (C2ME_REAL) 0;\n")
                .append("    out[0] = (C2ME_REAL) 0;\n")
                .append("    switch (k) {\n");
        for (int k = 0; k < noiseCount; k++) {
            generated.append("        case ").append(k).append(": c2me_surface_noise_").append(k)
                    .append("(c->x, 0, c->z, c->noiseDesc, c->noisePerms, c->noiseMasks, c->noiseDoubles, ")
                    .append("c->blendDesc, c->blendPerms, c->blendMasks, c->blendDoubles, c->simplexPerm, ")
                    .append("unused, out); break;\n");
        }
        generated.append("        default: break;\n    }\n    return out[0];\n}\n\n");
        generated.append("static int c2me_surface_rule(c2me_surf_ctx* c) {\n")
                .append(compiler.rule)
                .append("    return -1;\n}\n");
        LOGGER.info("Surface rules compiled for the GPU: {} noises, {} biome sets, {} states, {} randoms, {} chars",
                noiseCount, compiler.biomeSets.size(), compiler.palette.size(), compiler.randoms.size(),
                generated.length());
        return new Spec(defines, generated.toString(), List.copyOf(compiler.noiseRoots),
                List.copyOf(compiler.biomeSets), List.copyOf(compiler.palette), bands, seeds,
                minY, height, minGenY, genDepth, access.c2me$defaultBlock());
    }

    // ---------------------------------------------------------------------------------------
    // rules

    private void emitRule(SurfaceRules.RuleSource source, String indent) {
        if (source instanceof ISequenceRuleSourceAccess sequence) {
            for (SurfaceRules.RuleSource item : sequence.c2me$sequence()) emitRule(item, indent);
        } else if (source instanceof ITestRuleSourceAccess test) {
            this.rule.append(indent).append("if (").append(emitCondition(test.c2me$ifTrue())).append(") {\n");
            emitRule(test.c2me$thenRun(), indent + "    ");
            this.rule.append(indent).append("}\n");
        } else if (source instanceof IBlockRuleSourceAccess block) {
            this.rule.append(indent).append("return ").append(codeOf(block.c2me$resultState())).append(";\n");
        } else if (source == SurfaceRules.bandlands()) {
            this.rule.append(indent).append("return c2me_surf_band(c);\n");
        } else {
            throw new UnsupportedRuleException("no emitter for rule " + source.getClass().getName());
        }
    }

    // ---------------------------------------------------------------------------------------
    // conditions

    private String emitCondition(SurfaceRules.ConditionSource source) {
        if (source instanceof INotConditionSourceAccess not) {
            return "(!(" + emitCondition(not.c2me$target()) + "))";
        }
        if (source instanceof IBiomeConditionSourceAccess biome) {
            List<ResourceKey<Biome>> keys = List.copyOf(biome.c2me$biomes());
            int set = this.biomeSets.indexOf(keys);
            if (set < 0) {
                set = this.biomeSets.size();
                this.biomeSets.add(keys);
            }
            return "c2me_surf_biome_in(c, " + set + ")";
        }
        if (source instanceof INoiseThresholdConditionSourceAccess threshold) {
            NormalNoise noise = this.randomState.getOrCreateNoise(threshold.c2me$noise());
            int k = noiseOf(noise, 1.0);
            return "c2me_surf_noise_between(c, " + k + ", " + literal(threshold.c2me$minThreshold())
                    + ", " + literal(threshold.c2me$maxThreshold()) + ")";
        }
        if (source instanceof IVerticalGradientConditionSourceAccess gradient) {
            ResourceLocation name = gradient.c2me$randomName();
            PositionalRandomFactory factory = this.randomState.getOrCreateRandomFactory(name);
            if (!(factory instanceof IXoroshiroFactoryAccess)) {
                throw new UnsupportedRuleException("the random " + name + " is not a Xoroshiro factory");
            }
            int which = randomOf(factory);
            return "c2me_surf_vgrad(c, " + which + ", " + resolve(gradient.c2me$trueAtAndBelow())
                    + ", " + resolve(gradient.c2me$falseAtAndAbove()) + ")";
        }
        if (source instanceof IYConditionSourceAccess y) {
            return "c2me_surf_y_above(c, " + resolve(y.c2me$anchor()) + ", "
                    + y.c2me$surfaceDepthMultiplier() + ", " + (y.c2me$addStoneDepth() ? 1 : 0) + ")";
        }
        if (source instanceof IWaterConditionSourceAccess water) {
            return "c2me_surf_water(c, " + water.c2me$offset() + ", "
                    + water.c2me$surfaceDepthMultiplier() + ", " + (water.c2me$addStoneDepth() ? 1 : 0) + ")";
        }
        if (source instanceof IStoneDepthCheckAccess stone) {
            return "c2me_surf_stone_depth(c, " + stone.c2me$offset() + ", "
                    + (stone.c2me$addSurfaceDepth() ? 1 : 0) + ", " + stone.c2me$secondaryDepthRange()
                    + ", " + (stone.c2me$surfaceType() == CaveSurface.CEILING ? 1 : 0) + ")";
        }
        if (source == SurfaceRules.steep()) return "c2me_surf_is_steep(c)";
        if (source == SurfaceRules.hole()) return "c2me_surf_hole(c)";
        if (source == SurfaceRules.temperature()) return "c2me_surf_cold(c)";
        if (source == SurfaceRules.abovePreliminarySurface()) return "c2me_surf_above_preliminary(c)";
        throw new UnsupportedRuleException("no emitter for condition " + source.getClass().getName());
    }

    /** VerticalAnchor.resolveY against the dimension's generation context. */
    private int resolve(VerticalAnchor anchor) {
        if (anchor instanceof VerticalAnchor.Absolute absolute) return absolute.y();
        if (anchor instanceof VerticalAnchor.AboveBottom above) return this.minGenY + above.offset();
        if (anchor instanceof VerticalAnchor.BelowTop below) {
            return this.genDepth - 1 + this.minGenY - below.offset();
        }
        throw new UnsupportedRuleException("no emitter for anchor " + anchor.getClass().getName());
    }

    private static String literal(double v) {
        if (Double.isNaN(v)) return "NAN";
        if (Double.isInfinite(v)) return v > 0 ? "INFINITY" : "(-INFINITY)";
        return "(" + Double.toString(v) + ")";
    }

    // ---------------------------------------------------------------------------------------
    // tables

    /** The index of a noise sampled at (x * scale, 0, z * scale) by its own generated function. */
    private int noiseOf(NormalNoise noise, double scale) {
        String key = System.identityHashCode(noise) + "@" + scale;
        Integer index = this.noiseIndex.get(key);
        if (index != null) return index;
        int k = this.noises.size();
        this.noises.add(noise);
        this.noiseIndex.put(key, k);
        // A holder the emitter only reads the sampler from; the parameters are not consulted.
        DensityFunction.NoiseHolder holder = new DensityFunction.NoiseHolder(
                Holder.direct(new NormalNoise.NoiseParameters(0, 1.0)), noise);
        AstNode x = scale == 1.0 ? CoordinateNode.AXIS_X : new MulNode(CoordinateNode.AXIS_X, new ConstantNode(scale));
        AstNode z = scale == 1.0 ? CoordinateNode.AXIS_Z : new MulNode(CoordinateNode.AXIS_Z, new ConstantNode(scale));
        AstNode root = new GenericShiftedNoiseNode(x, new ConstantNode(0.0), z, holder);
        this.noiseRoots.add(OptoPasses.optimizeOCL(root).optimized());
        return k;
    }

    private int randomOf(PositionalRandomFactory factory) {
        Integer index = this.randomIndex.get(factory);
        if (index != null) return index;
        int k = this.randoms.size();
        this.randoms.add(factory);
        this.randomIndex.put(factory, k);
        return k;
    }

    private int codeOf(BlockState state) {
        Integer code = this.paletteIndex.get(state);
        if (code != null) return code;
        int k = this.palette.size();
        this.palette.add(state);
        this.paletteIndex.put(state, k);
        return k;
    }
}
