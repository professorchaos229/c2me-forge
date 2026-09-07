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

import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.EndIslandAccess;
import com.ishland.c2me.opts.accel.gpu.common.ducks.INoiseInternals.SimplexNoiseAccess;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.AddNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.DivNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MaxNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MaxShortNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MinNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MinShortNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MulNode;
import com.ishland.c2me.opts.dfc.common.ast.conversion.ToF32Node;
import com.ishland.c2me.opts.dfc.common.ast.conversion.ToF64Node;
import com.ishland.c2me.opts.dfc.common.ast.misc.CacheLikeNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantF32Node;
import com.ishland.c2me.opts.dfc.common.ast.misc.InterpolatedNoiseSamplerNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.CoordinateNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.EndIslandsNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.Multi2SingleNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.RangeChoiceNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.RootNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.YClampedGradientNode;
import com.ishland.c2me.opts.dfc.common.ast.noise.DFTWeirdScaledSamplerNode;
import com.ishland.c2me.opts.dfc.common.ast.noise.GenericShiftedNoiseNode;
import com.ishland.c2me.opts.dfc.common.ast.spline.SplineNormalNode;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import com.ishland.c2me.opts.dfc.common.ast.unary.AbsNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.CeilNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.CosNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.CubeNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.FloorNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.NegMulNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.SinNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.SqrtNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.SquareNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.SqueezeNode;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;

import java.util.Map;

/**
 * Turns a density-function AST into OpenCL C.
 *
 * <p>This is independent work built on the MIT-licensed AST that {@code c2me-opts-dfc}
 * produces; it carries no code from upstream's proprietary OpenCL module. The JVM bytecode
 * backend in that same MIT module is the structural model.
 *
 * <p>Nodes with no OpenCL emitter make the whole graph ineligible rather than silently
 * producing something that differs from the CPU result -- see {@link UnsupportedNodeException}.
 * Callers must treat that as "run this graph on the CPU", and must say so loudly, because a
 * silent fallback is indistinguishable from GPU acceleration that simply is not helping.
 */
public class CLKernelGen {

    /** Thrown when the graph contains a node type with no OpenCL emitter. */
    public static class UnsupportedNodeException extends RuntimeException {
        public UnsupportedNodeException(AstNode node) {
            super("No OpenCL emitter for density function node type: " + node.getClass().getName());
        }

        public UnsupportedNodeException(AstNode node, String what) {
            super("No OpenCL emitter for " + what);
        }
    }

    /** How a {@link CacheLikeNode} relates the delegate's value to its own. */
    private enum CacheKind {
        /** A true cache: same value, computed less often. */
        PASS_THROUGH,
        /** Quart-aligned x and z, y forced to zero. */
        FLAT_CACHE,
        /** Trilinear blend of cell corners; not a function of one position. */
        INTERPOLATED,
        /** Some cache-like this does not know about. */
        UNKNOWN
    }

    private static CacheKind cacheKind(CacheLikeNode node) {
        Object cache = node.getCacheLike();
        if (cache instanceof DensityFunctions.Marker marker) {
            // An unwrapped marker computes nothing of its own -- the caching appears only once
            // a NoiseChunk wraps it. But a graph compiled before that wrapping will be evaluated
            // after it, so the marker is judged by what it is going to become.
            //
            // Compared by name rather than against the enum constants on purpose: naming a
            // constant loads DensityFunctions, whose static initialiser needs the registries,
            // and this method is also called from the standalone parity harness where they are
            // not bootstrapped. Reaching a Marker at all means the enum already exists.
            return switch (marker.type().name()) {
                case "Interpolated" -> CacheKind.INTERPOLATED;
                case "FlatCache" -> CacheKind.FLAT_CACHE;
                case "Cache2D", "CacheOnce", "CacheAllInCell" -> CacheKind.PASS_THROUGH;
                default -> CacheKind.UNKNOWN;
            };
        }
        if (cache instanceof NoiseChunk.NoiseInterpolator) return CacheKind.INTERPOLATED;
        if (cache instanceof NoiseChunk.FlatCache) return CacheKind.FLAT_CACHE;
        if (cache instanceof NoiseChunk.Cache2D
                || cache instanceof NoiseChunk.CacheOnce
                || cache instanceof NoiseChunk.CacheAllInCell) {
            return CacheKind.PASS_THROUGH;
        }
        // Deliberately not optimistic. A cache-like from some mod may quantise or interpolate
        // just as vanilla's two do, and guessing wrong changes terrain silently.
        return CacheKind.UNKNOWN;
    }

    private static String describeCache(CacheLikeNode node) {
        Object cache = node.getCacheLike();
        String name = cache instanceof DensityFunctions.Marker marker
                ? "marker " + marker.type()
                : cache.getClass().getName();
        return "cache-like density function: " + name;
    }

    private static final Map<Class<? extends AstNode>, CLEmitter<?>> EMITTERS =
            new Reference2ReferenceOpenHashMap<>();

    private static <T extends AstNode> void register(Class<T> type, CLEmitter<T> emitter) {
        EMITTERS.put(type, emitter);
    }

    static {
        // --- constants and coordinates ---------------------------------------------------
        register(ConstantNode.class, (node, ctx) ->
                ctx.declare("const", literal(node.getValue())));
        register(ConstantF32Node.class, (node, ctx) ->
                ctx.declare("constf", literal(node.getValue())));
        // The block fill hands every interpolated value in as an array; a slot of it is what
        // an interpolated marker means to the outer graph. See InterpolatedGridNode.
        register(InterpolatedGridNode.class, (node, ctx) ->
                ctx.declare("interp", "c2me_interp[" + node.index() + "]"));
        register(CoordinateNode.class, (node, ctx) -> switch (node.axis) {
            case X -> ctx.declare("cx", "(C2ME_REAL)(" + ctx.coordinate(CLGenContext.AXIS_X) + ")");
            case Y -> ctx.declare("cy", "(C2ME_REAL)(" + ctx.coordinate(CLGenContext.AXIS_Y) + ")");
            case Z -> ctx.declare("cz", "(C2ME_REAL)(" + ctx.coordinate(CLGenContext.AXIS_Z) + ")");
        });

        // --- binary ------------------------------------------------------------------------
        register(AddNode.class, (node, ctx) -> binary(node.left, node.right, "+", "add", ctx));
        register(MulNode.class, (node, ctx) -> binary(node.left, node.right, "*", "mul", ctx));
        register(DivNode.class, (node, ctx) -> binary(node.left, node.right, "/", "div", ctx));
        register(MinNode.class, (node, ctx) -> {
            String l = emit(node.left, ctx), r = emit(node.right, ctx);
            return ctx.declare("min", "fmin(" + l + ", " + r + ")");
        });
        register(MaxNode.class, (node, ctx) -> {
            String l = emit(node.left, ctx), r = emit(node.right, ctx);
            return ctx.declare("max", "fmax(" + l + ", " + r + ")");
        });

        // Short-circuiting min/max: vanilla skips evaluating the right operand when the left
        // already decides the result. That is not just an optimisation -- the right operand can
        // be an expensive noise lookup -- so the branch is preserved when the operand is costly.
        //
        // When it is cheap the branch is pure loss, and dropping it needs no reasoning about
        // approximation because the two forms are the *same value*. rightMin is a lower bound on
        // the right operand, so whenever the guard fails -- l < rightMin -- it follows that
        // l < rightMin <= r, and fmin(l, r) is l, which is exactly what the guarded form returns.
        // The branch only ever avoided work, never changed an answer, so computing it
        // unconditionally is bit-identical. The same argument mirrors for max.
        register(MinShortNode.class, (node, ctx) -> {
            String l = emit(node.left, ctx);
            if (ctx.isCheap(node.right)) {
                String r = emit(node.right, ctx);
                return ctx.declare("minsh", "fmin(" + l + ", " + r + ")");
            }
            String out = ctx.nextVar("minsh");
            ctx.append("C2ME_REAL " + out + " = " + l + ";");
            ctx.append("if (" + l + " >= " + literal(node.rightMin) + ") {");
            ctx.pushScope();
            String r = emit(node.right, ctx);
            ctx.append("    " + out + " = fmin(" + l + ", " + r + ");");
            ctx.popScope();
            ctx.append("}");
            return out;
        });
        register(MaxShortNode.class, (node, ctx) -> {
            String l = emit(node.left, ctx);
            if (ctx.isCheap(node.right)) {
                String r = emit(node.right, ctx);
                return ctx.declare("maxsh", "fmax(" + l + ", " + r + ")");
            }
            String out = ctx.nextVar("maxsh");
            ctx.append("C2ME_REAL " + out + " = " + l + ";");
            ctx.append("if (" + l + " <= " + literal(node.rightMax) + ") {");
            ctx.pushScope();
            String r = emit(node.right, ctx);
            ctx.append("    " + out + " = fmax(" + l + ", " + r + ");");
            ctx.popScope();
            ctx.append("}");
            return out;
        });

        // --- unary -------------------------------------------------------------------------
        register(AbsNode.class, (node, ctx) -> unary(node.operand, "fabs(%s)", "abs", ctx));
        register(SquareNode.class, (node, ctx) -> {
            String v = emit(node.operand, ctx);
            return ctx.declare("sq", v + " * " + v);
        });
        register(CubeNode.class, (node, ctx) -> {
            String v = emit(node.operand, ctx);
            return ctx.declare("cube", v + " * " + v + " * " + v);
        });
        register(CeilNode.class, (node, ctx) -> unary(node.operand, "ceil(%s)", "ceil", ctx));
        register(FloorNode.class, (node, ctx) -> unary(node.operand, "floor(%s)", "floor", ctx));
        register(SinNode.class, (node, ctx) -> unary(node.operand, "sin(%s)", "sin", ctx));
        register(CosNode.class, (node, ctx) -> unary(node.operand, "cos(%s)", "cos", ctx));
        register(SqrtNode.class, (node, ctx) -> unary(node.operand, "sqrt(%s)", "sqrt", ctx));
        // vanilla halfNegative / quarterNegative: scale only the negative half
        register(NegMulNode.class, (node, ctx) -> {
            String v = emit(node.operand, ctx);
            return ctx.declare("negmul",
                    "(" + v + " > 0.0 ? " + v + " : " + v + " * " + literal(node.negMul) + ")");
        });
        // vanilla squeeze: clamp to [-1,1] then d/2 - d*d*d/24
        register(SqueezeNode.class, (node, ctx) -> {
            String v = emit(node.operand, ctx);
            String c = ctx.declare("sqzc", "clamp(" + v + ", -1.0, 1.0)");
            return ctx.declare("sqz", c + " / 2.0 - " + c + " * " + c + " * " + c + " / 24.0");
        });

        // --- conversions -------------------------------------------------------------------
        // The AST distinguishes f32 and f64 evaluation; in OpenCL both are held as double and
        // the narrowing is made explicit so rounding matches the CPU path.
        register(ToF32Node.class, (node, ctx) -> {
            String v = emit(node.next, ctx);
            return ctx.declare("tof32", "(C2ME_REAL)(float)(" + v + ")");
        });
        register(ToF64Node.class, (node, ctx) -> emit(node.next, ctx));

        // --- control flow --------------------------------------------------------------------
        register(RangeChoiceNode.class, (node, ctx) -> {
            String in = emit(node.input, ctx);

            // Both arms cheap: compute both and select. A wavefront straddling the range boundary
            // executes both sides regardless, so the branch was buying nothing and costing the
            // divergence -- and range boundaries follow terrain features, which is exactly where
            // neighbouring positions disagree. Unlike the min/max case this genuinely evaluates
            // work that the branch would have skipped; it is a win only because the arms are
            // small, which is what isCheap is for.
            if (ctx.isCheap(node.whenInRange) && ctx.isCheap(node.whenOutOfRange)) {
                String whenIn = emit(node.whenInRange, ctx);
                String whenOut = emit(node.whenOutOfRange, ctx);
                return ctx.declare("range", "(" + in + " >= " + literal(node.minInclusive)
                        + " && " + in + " < " + literal(node.maxExclusive)
                        + ") ? " + whenIn + " : " + whenOut);
            }

            String out = ctx.nextVar("range");
            ctx.append("C2ME_REAL " + out + ";");
            ctx.append("if (" + in + " >= " + literal(node.minInclusive)
                    + " && " + in + " < " + literal(node.maxExclusive) + ") {");
            ctx.pushScope();
            String whenIn = emit(node.whenInRange, ctx);
            ctx.append("    " + out + " = " + whenIn + ";");
            ctx.popScope();
            ctx.append("} else {");
            ctx.pushScope();
            String whenOut = emit(node.whenOutOfRange, ctx);
            ctx.append("    " + out + " = " + whenOut + ";");
            ctx.popScope();
            ctx.append("}");
            return out;
        });
        // --- structural wrappers ---------------------------------------------------------------
        // RootNode and Multi2SingleNode carry no arithmetic; they mark where the DFC switches
        // between its single-value and array evaluation strategies. On the GPU every work item
        // computes one position, so both are transparent.
        register(RootNode.class, (node, ctx) -> emit(node.next, ctx));
        register(Multi2SingleNode.class, (node, ctx) -> emit(node.next, ctx));

        // DelegateNode is deliberately absent from this registry. The DFC wraps density
        // functions it has no binding for in one, and it works by calling back into the
        // original Java object -- which a kernel cannot do. Leaving it unregistered is what
        // makes such a graph report itself unsupported instead of silently losing the node.

        // --- caches and delegates ------------------------------------------------------------
        // Most of vanilla's "cache" wrappers really are caches: they change when a value is
        // recomputed, not what it is. Each GPU work item evaluates one position on its own, so
        // there is nothing to cache across and those are pass-through.
        //
        // Two of the five are not caches at all, and treating them as one silently changes the
        // terrain:
        //
        //   flat_cache   samples at the quart-aligned position with y forced to zero, and hands
        //                that one value to every block in the 4x4 column. Passing it through
        //                would evaluate at the exact position instead -- close, never equal.
        //   interpolated samples only the eight corners of a cell and returns a trilinear blend
        //                between them. There is no position at which the delegate produces that
        //                value, so it cannot be emitted pointwise at all.
        //
        // interpolated is therefore rejected, which is also what makes the integration work:
        // the graph handed to the GPU is the *inside* of an interpolator, so no interpolator
        // node appears within it, and one that did would be a nesting vanilla never produces.
        register(CacheLikeNode.class, (node, ctx) -> {
            CacheKind kind = cacheKind(node);
            switch (kind) {
                case PASS_THROUGH:
                    return emit(node.getDelegate(), ctx);
                case FLAT_CACHE: {
                    // QuartPos.toBlock(QuartPos.fromBlock(v)) is (v >> 2) << 2 in Java, which is
                    // v & ~3 in two's complement -- written as the mask because OpenCL C leaves
                    // right shift of a negative signed value less pinned down than Java does.
                    String x = ctx.nextVar("fcx");
                    String z = ctx.nextVar("fcz");
                    ctx.append("int " + x + " = " + ctx.coordinate(CLGenContext.AXIS_X) + " & ~3;");
                    ctx.append("int " + z + " = " + ctx.coordinate(CLGenContext.AXIS_Z) + " & ~3;");
                    ctx.pushCoordinates(x, "0", z);
                    String value = emit(node.getDelegate(), ctx);
                    ctx.popCoordinates();
                    // Re-declared outside the substitution so callers may reuse it there.
                    return ctx.declare("flatcache", value);
                }
                default:
                    throw new UnsupportedNodeException(node, describeCache(node));
            }
        });

        // BlendedNoise: the main terrain shape function.
        register(InterpolatedNoiseSamplerNode.class, (node, ctx) -> ctx.sampleBlended(node.sampler));

        // End islands. Only the End reaches this, but without it any End graph would report
        // itself unsupported and generate on the CPU.
        register(EndIslandsNode.class, (node, ctx) -> {
            int[] perm = ((SimplexNoiseAccess) (Object)
                    ((EndIslandAccess) (Object) node.endIslands).c2me$islandNoise()).c2me$simplexP();
            return ctx.sampleEndIslands(node.endIslands, perm);
        });

        // --- splines -------------------------------------------------------------------------
        // CubicSpline.Multipoint.apply, transcribed. Evaluated in float throughout, because
        // vanilla does: the coordinate, the point values and the interpolation are all float,
        // and doing it in double gives different terrain.
        //
        // Emitted as an if/else chain over the intervals rather than a loop, so that only the
        // one or two point values the chosen interval needs are evaluated -- matching vanilla,
        // where values.get(i).apply() is called lazily. Those values can be whole noise
        // sub-graphs, so evaluating all of them would be both wrong and very slow.
        register(SplineNormalNode.class, (node, ctx) -> {
            // A spline whose control values are all constants is data, and emitting it as data
            // instead of as an unrolled branch chain is the single biggest thing that keeps this
            // kernel compilable. Terrain splines nest -- a spline's values are usually other
            // splines -- so unrolling multiplies, and on Amarena's graph it produced a 61.8 MB
            // kernel with 74,517 branches that the driver had not compiled in fifty minutes.
            //
            // Only the all-constant case can be converted. Where a value is a sub-graph the
            // branches are doing lazy evaluation: exactly one arm is computed, and a table would
            // force all of them, which is the same explosion moved from compile time to run time.
            // Those keep the chain below. In practice the leaves of a nested spline are the
            // constant ones and there are far more of them than of the branching kind.
            float[] constants = constantSplineTable(node);
            if (constants != null) {
                String coordC = emit(node.coordinate, ctx);
                String coordF = ctx.declareFloat("splc", "(float)(" + coordC + ")");
                String table = ctx.internTable("spl", constants);
                return ctx.declare("splr", "(C2ME_REAL) c2me_spline_tab(" + coordF + ", "
                        + table + ", " + node.locations.length + ")");
            }

            // Values that are computed but cheap: evaluate them all into a small array and index
            // it, instead of the branch chain. Same reasoning as the range choice above -- the
            // chain's laziness is worth nothing to a wavefront whose lanes sit in different
            // intervals, and terrain splines are precisely where neighbouring positions differ.
            if (allCheap(node.values, ctx)) {
                String coordC2 = emit(node.coordinate, ctx);
                String coordF2 = ctx.declareFloat("splc", "(float)(" + coordC2 + ")");
                int n = node.locations.length;
                float[] locDer = new float[n * 2];
                for (int i = 0; i < n; i++) {
                    locDer[i] = node.locations[i];
                    locDer[n + i] = node.derivatives[i];
                }
                String table = ctx.internTable("spld", locDer);
                String array = ctx.nextVar("splvals");
                ctx.append("float " + array + "[" + n + "];");
                for (int i = 0; i < n; i++) {
                    String v = emit(node.values[i], ctx);
                    ctx.append(array + "[" + i + "] = (float)(" + v + ");");
                }
                return ctx.declare("splr", "(C2ME_REAL) c2me_spline_dyn(" + coordF2 + ", "
                        + array + ", " + table + ", " + n + ")");
            }

            String coordD = emit(node.coordinate, ctx);
            String coord = ctx.declareFloat("splc", "(float)(" + coordD + ")");
            String out = ctx.nextVar("spl");
            ctx.append("float " + out + ";");

            int last = node.locations.length - 1;
            for (int i = 0; i <= last; i++) {
                String test = i == 0
                        ? "if (" + coord + " < " + fLiteral(node.locations[0]) + ") {"
                        : "} else if (" + coord + " < " + fLiteral(node.locations[i]) + ") {";
                ctx.append(test);
                ctx.pushScope();
                if (i == 0) {
                    // below the first location: linear extension off point 0
                    emitLinearExtend(ctx, out, coord, node, 0);
                } else {
                    emitSplineInterval(ctx, out, coord, node, i - 1);
                }
                ctx.popScope();
            }
            ctx.append("} else {");
            ctx.pushScope();
            // at or beyond the last location: linear extension off the last point
            emitLinearExtend(ctx, out, coord, node, last);
            ctx.popScope();
            ctx.append("}");
            return ctx.declare("splr", "(C2ME_REAL) " + out);
        });

        // --- noise ---------------------------------------------------------------------------
        // ShiftedNoise: the x/y/z scaling is already folded into the input sub-graphs by the
        // DFC frontend, so this only has to evaluate them and sample.
        register(GenericShiftedNoiseNode.class, (node, ctx) -> {
            String x = emit(node.inputX, ctx);
            String y = emit(node.inputY, ctx);
            String z = emit(node.inputZ, ctx);
            return ctx.sampleNoise(requireNoise(node.noise), x, y, z);
        });

        // WeirdScaledSampler: rarity = mapper(input); result = rarity * |noise(pos / rarity)|.
        // Note the sample position is the raw block coordinate divided by the rarity, not the
        // input value -- getting that wrong yields plausible-looking but entirely wrong caves.
        register(DFTWeirdScaledSamplerNode.class, (node, ctx) -> {
            String in = emit(node.input, ctx);
            String rarityFn = switch (node.mapper) {
                case TYPE1 -> "c2me_spaghetti_rarity_3d";
                case TYPE2 -> "c2me_spaghetti_rarity_2d";
            };
            String rarity = ctx.declare("rarity", rarityFn + "(" + in + ")");
            String sample = ctx.sampleNoise(requireNoise(node.noise),
                    "((C2ME_REAL)(" + ctx.coordinate(CLGenContext.AXIS_X) + ")) / " + rarity,
                    "((C2ME_REAL)(" + ctx.coordinate(CLGenContext.AXIS_Y) + ")) / " + rarity,
                    "((C2ME_REAL)(" + ctx.coordinate(CLGenContext.AXIS_Z) + ")) / " + rarity);
            return ctx.declare("weird", rarity + " * fabs(" + sample + ")");
        });

        register(YClampedGradientNode.class, (node, ctx) -> {
            String t = ctx.declare("ygt", "clamp(((C2ME_REAL)("
                    + ctx.coordinate(CLGenContext.AXIS_Y) + ") - " + literal(node.fromY) + ") / ("
                    + literal(node.toY) + " - " + literal(node.fromY) + "), 0.0, 1.0)");
            return ctx.declare("yg", literal(node.fromValue) + " + " + t + " * ("
                    + literal(node.toValue) + " - " + literal(node.fromValue) + ")");
        });
    }

    /**
     * A NoiseHolder can legitimately hold a null sampler (vanilla treats that as constant
     * zero), but the kernel has nothing to sample in that case. Rather than emit a silent zero
     * that might mask a real problem, the graph is declared unsupported and falls back to CPU.
     */
    private static NormalNoise requireNoise(DensityFunction.NoiseHolder holder) {
        NormalNoise noise = holder.noise();
        if (noise == null) {
            throw new UnsupportedNodeException(CoordinateNode.AXIS_X) {
                @Override
                public String getMessage() {
                    return "Density function references a NoiseHolder with no sampler";
                }
            };
        }
        return noise;
    }

    /**
     * CubicSpline.Multipoint.linearExtend at point {@code i}.
     *
     * <p>The {@code derivative == 0} short-circuit is reproduced rather than folded into the
     * arithmetic: {@code v + 0 * (coord - loc)} is not identical to {@code v} when
     * {@code coord - loc} is infinite or NaN, and spline coordinates do reach extremes.
     */
    /**
     * The spline as a flat {@code locations|values|derivatives} table, or null if it has to stay
     * as code.
     *
     * <p>Null whenever any control value is something other than a constant, because then the
     * unrolled branches are load-bearing -- see the note at the call site.
     */
    private static float[] constantSplineTable(SplineNormalNode node) {
        int n = node.locations.length;
        if (n < 2) return null;  // a one-point spline is all linear extension; leave it alone
        float[] out = new float[n * 3];
        for (int i = 0; i < n; i++) {
            AstNode value = node.values[i];
            float v;
            if (value instanceof ConstantF32Node c) {
                v = c.getValue();
            } else if (value instanceof ConstantNode c) {
                // The unrolled path casts the double to float at the same point, so this matches.
                v = (float) c.getValue();
            } else {
                return null;
            }
            out[i] = node.locations[i];
            out[n + i] = v;
            out[2 * n + i] = node.derivatives[i];
        }
        return out;
    }

    /** True if every control value is cheap enough to evaluate speculatively. */
    private static boolean allCheap(AstNode[] values, CLGenContext ctx) {
        if (values.length < 2) return false;  // one point is all linear extension; leave it alone
        for (AstNode value : values) {
            if (!ctx.isCheap(value)) return false;
        }
        return true;
    }

    private static void emitLinearExtend(CLGenContext ctx, String out, String coord,
                                         SplineNormalNode node, int i) {
        String v = emit(node.values[i], ctx);
        String vf = ctx.declareFloat("splv", "(float)(" + v + ")");
        if (node.derivatives[i] == 0.0f) {
            ctx.append("    " + out + " = " + vf + ";");
        } else {
            ctx.append("    " + out + " = " + vf + " + " + fLiteral(node.derivatives[i])
                    + " * (" + coord + " - " + fLiteral(node.locations[i]) + ");");
        }
    }

    /** Cubic interpolation between spline points {@code i} and {@code i + 1}. */
    private static void emitSplineInterval(CLGenContext ctx, String out, String coord,
                                           SplineNormalNode node, int i) {
        float loc0 = node.locations[i];
        float loc1 = node.locations[i + 1];
        String t = ctx.declareFloat("splt",
                "(" + coord + " - " + fLiteral(loc0) + ") / (" + fLiteral(loc1) + " - " + fLiteral(loc0) + ")");

        String v0 = ctx.declareFloat("splv", "(float)(" + emit(node.values[i], ctx) + ")");
        String v1 = ctx.declareFloat("splv", "(float)(" + emit(node.values[i + 1], ctx) + ")");

        String span = fLiteral(loc1) + " - " + fLiteral(loc0);
        String d8 = ctx.declareFloat("spla",
                fLiteral(node.derivatives[i]) + " * (" + span + ") - (" + v1 + " - " + v0 + ")");
        String d9 = ctx.declareFloat("splb",
                "-" + fLiteral(node.derivatives[i + 1]) + " * (" + span + ") + (" + v1 + " - " + v0 + ")");

        // Mth.lerp(t, a, b) == a + t * (b - a); spelled out so the operation order matches
        String lerpV = ctx.declareFloat("spll", v0 + " + " + t + " * (" + v1 + " - " + v0 + ")");
        String lerpD = ctx.declareFloat("spld", d8 + " + " + t + " * (" + d9 + " - " + d8 + ")");
        ctx.append("    " + out + " = " + lerpV + " + " + t + " * (1.0f - " + t + ") * " + lerpD + ";");
    }

    /** OpenCL C float literal, with the {@code f} suffix so it is not widened to double. */
    public static String fLiteral(float value) {
        if (Float.isNaN(value)) return "nan((uint) 0)";
        if (value == Float.POSITIVE_INFINITY) return "INFINITY";
        if (value == Float.NEGATIVE_INFINITY) return "(-INFINITY)";
        String s = Float.toString(value);
        if (s.contains("E")) {
            s = String.format(java.util.Locale.ROOT, "%.9e", value);
        }
        return "(" + s + "f)";
    }

    private static String binary(AstNode left, AstNode right, String op, String prefix, CLGenContext ctx) {
        String l = emit(left, ctx);
        String r = emit(right, ctx);
        return ctx.declare(prefix, l + " " + op + " " + r);
    }

    private static String unary(AstNode operand, String template, String prefix, CLGenContext ctx) {
        String v = emit(operand, ctx);
        return ctx.declare(prefix, String.format(template, v));
    }

    /**
     * OpenCL C double literal.
     *
     * <p>Java's {@code Double.toString} can emit forms a C compiler reads as float, and
     * non-finite values have no literal syntax at all, so both are handled explicitly. Getting
     * this wrong shows up as terrain that is subtly wrong rather than as a compile error.
     */
    public static String literal(double value) {
        if (Double.isNaN(value)) return "nan((uint) 0)";
        if (value == Double.POSITIVE_INFINITY) return "INFINITY";
        if (value == Double.NEGATIVE_INFINITY) return "(-INFINITY)";
        String s = Double.toString(value);
        if (s.contains("E")) {
            s = String.format(java.util.Locale.ROOT, "%.17e", value);
        }
        return "(" + s + ")";
    }

    /**
     * Emits {@code node}, reusing an existing variable if the node was already emitted.
     *
     * <p>Three ways a node can be satisfied, in order of preference: a variable already holding
     * its value in an open scope; a call to a function generated for its shape; or emitting the
     * code inline. The middle one is what keeps a modded graph's kernel to a size a driver will
     * compile -- see {@link CLGenContext} for why scope-limited reuse alone is not enough.
     *
     * @return name of the variable holding the node's value
     * @throws UnsupportedNodeException if any node in the graph has no emitter
     */
    public static String emit(AstNode node, CLGenContext ctx) {
        String existing = ctx.lookup(node);
        if (existing != null) return existing;

        if (ctx.shouldOutline(node)) {
            String function = ctx.outlinedFunction(node);
            if (function == null) function = outline(node, ctx);
            // Bound to a variable rather than left as a call expression, so that a second use in
            // the same scope reuses the value instead of calling again.
            String var = ctx.declare("call", ctx.callOutlined(function));
            ctx.remember(node, var);
            return var;
        }

        String var = emitInline(node, ctx);
        ctx.remember(node, var);
        return var;
    }

    /**
     * Generates the function for {@code node} and returns its name.
     *
     * <p>The body is built in its own frame, so everything it emits -- including the functions
     * its children need -- lands inside it rather than in whatever body was open at the call
     * site. Children finish first, which is what puts the definitions in dependency order.
     */
    private static String outline(AstNode node, CLGenContext ctx) {
        String name = ctx.beginFunction(node);
        String result;
        try {
            result = emitInline(node, ctx);
        } catch (RuntimeException | Error e) {
            // Leaving a half-built frame open would corrupt every body above it, and the
            // unsupported-node path throws through here routinely.
            ctx.abortFunction(node);
            throw e;
        }
        ctx.endFunction(name, result);
        return name;
    }

    @SuppressWarnings("unchecked")
    private static String emitInline(AstNode node, CLGenContext ctx) {
        CLEmitter<AstNode> emitter = (CLEmitter<AstNode>) EMITTERS.get(node.getClass());
        if (emitter == null) throw new UnsupportedNodeException(node);
        return emitter.emit(node, ctx);
    }

    /** True if every node in the graph has an OpenCL emitter. */
    public static boolean isSupported(AstNode node) {
        return unsupportedTypes(node).isEmpty();
    }

    /**
     * Every distinct node type in the graph with no OpenCL emitter.
     *
     * <p>Exists so a fallback can say *why* it happened. A graph that drops to the CPU because
     * of one unbound density function is indistinguishable, from the outside, from GPU
     * acceleration that is simply not helping -- and that is the most likely way for this whole
     * feature to appear installed and do nothing. Reporting the offending type names turns a
     * silent non-event into something actionable: usually a missing mod integration binding.
     *
     * <p>Note that an unknown density function does not reach here as itself. The DFC frontend
     * wraps types it has no binding for in a DelegateNode, which calls back into the original
     * function -- fine for the CPU backend, impossible on the GPU. So a DelegateNode in this
     * set means "some mod's density function has no DFC binding", and the log line naming it
     * is the pointer to which integration is missing.
     */
    public static java.util.Set<String> unsupportedTypes(AstNode node) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        collectUnsupported(node, out, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
        return out;
    }

    private static void collectUnsupported(AstNode node, java.util.Set<String> out,
                                           java.util.Set<AstNode> seen) {
        if (!seen.add(node)) return;
        if (!EMITTERS.containsKey(node.getClass())) {
            out.add(node.getClass().getName());
        } else if (node instanceof CacheLikeNode cacheLike) {
            // Registered, but only for some of the things it can wrap. Reporting the kind
            // rather than the class is what makes the log line say something useful: the class
            // is always CacheLikeNode, the kind is why this graph did not compile.
            CacheKind kind = cacheKind(cacheLike);
            if (kind != CacheKind.PASS_THROUGH && kind != CacheKind.FLAT_CACHE) {
                out.add(describeCache(cacheLike));
            }
        }
        for (AstNode child : node.getChildren()) {
            collectUnsupported(child, out, seen);
        }
    }

    /**
     * Emits {@code root} into {@code ctx} and assembles the translation unit around it.
     *
     * <p>The one way to build source. Every caller went through its own copy of these three
     * steps until outlining needed a planning pass ahead of emission, and three of the four
     * copies were by then already missing the constant-table preamble -- so the duplication had
     * cost something before it cost anything again.
     */
    public static String generate(CLGenContext ctx, AstNode root, String functionName) {
        ctx.planOutlining(root);
        String result = emit(root, ctx);
        return ctx.assemble(functionName, result);
    }

    /**
     * Generates one program evaluating several graphs fused: one function computes every root
     * at a position, sharing sub-graph results between them.
     *
     * <p>One program for a dimension's interpolators instead of one per interpolator, and one
     * evaluation of each shared sub-graph instead of one per root that mentions it -- measured
     * at 2.8x redundancy on Amarena's nine. The shared outlining plan already emits common
     * code once; the fused body is what makes the *work* shared too.
     */
    public static String generateDispatch(CLGenContext ctx, java.util.List<AstNode> roots,
                                          String functionName) {
        ctx.planOutlining(roots);
        ctx.emitRootsFused(roots, functionName, node -> emit(node, ctx));
        return ctx.assembleFused(roots.size());
    }
}
