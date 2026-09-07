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

import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Accumulates the generated OpenCL C while an AST graph is walked.
 *
 * <p>Emission is expression-oriented: every node yields the name of a variable holding its
 * value, and statements are appended in evaluation order. Because a density-function graph is
 * a DAG rather than a tree -- vanilla's routers reuse the same sub-function many times -- each
 * distinct node is emitted once and its variable reused. Without that, a real overworld router
 * expands into an unusably large kernel.
 *
 * <h2>Why that is not enough on its own, and what outlining does</h2>
 *
 * <p>Variable reuse is bounded by lexical scope, and on a modded graph almost every opportunity
 * to reuse crosses a scope boundary. A node first emitted inside a branch arm declares its
 * variable in that arm and cannot be referenced from anywhere else, so nested spline chains --
 * which is what terrain definitions are -- defeat it almost completely. Measured on Amarena's
 * overworld graph: <b>349,023 declarations covering 681 distinct expression shapes</b>, a 512x
 * redundancy, in a single 32.8 MB function the driver would not compile in thirty minutes.
 *
 * <p>So sharing has to happen somewhere scope cannot reach, which means a function. Sub-graphs
 * above a size threshold are emitted as their own OpenCL function taking the sample position as
 * parameters, and referenced by a call. That makes the emitted size a function of the number of
 * distinct sub-graph <i>shapes</i> rather than of how many times the graph expands, and it is
 * exactly what the reuse map was already trying to express -- only scoping stopped it being
 * usable.
 *
 * <p>Two properties survive the change, both load-bearing:
 *
 * <ul>
 *   <li><b>Laziness.</b> A call sitting inside a branch arm is still only made when that arm is
 *       taken. Short-circuiting min/max, range choices and non-constant splines keep evaluating
 *       exactly one side, which matters because the other side can be a noise lookup.</li>
 *   <li><b>Position substitution.</b> The position is passed in rather than captured, so a
 *       {@code flat_cache} evaluating its contents at a quart-aligned position calls the same
 *       function with different arguments. Under the old scheme that was a barrier scope which
 *       forbade reuse entirely; now it shares.</li>
 * </ul>
 */
public class CLGenContext {

    /** Sampling position and the buffers a generated kernel reads from. */
    public static final String KERNEL_PARAMS =
            "const int c2me_x, const int c2me_y, const int c2me_z, "
                    + "__global const int* c2me_noise_desc, "
                    + "__global const uchar* c2me_noise_perms, "
                    + "__global const uchar* c2me_noise_masks, "
                    + "__global const double* c2me_noise_doubles, "
                    + "__global const int* c2me_blend_desc, "
                    + "__global const uchar* c2me_blend_perms, "
                    + "__global const uchar* c2me_blend_masks, "
                    + "__global const double* c2me_blend_doubles, "
                    + "__global const int* c2me_simplex_perm";

    /**
     * The buffer arguments as passed on, matching {@link #KERNEL_PARAMS} after the position.
     *
     * <p>Every generated function declares the same parameter names, so forwarding them is
     * literal. Only the position differs between call sites.
     */
    private static final String KERNEL_ARGS =
            "c2me_noise_desc, c2me_noise_perms, c2me_noise_masks, c2me_noise_doubles, "
                    + "c2me_blend_desc, c2me_blend_perms, c2me_blend_masks, c2me_blend_doubles, "
                    + "c2me_simplex_perm";

    /**
     * Parameters a program may thread through every generated function, and the matching
     * arguments for every call between them. Empty for the density programs; the block fill
     * uses them to hand each block's interpolated values down to the graphs without a global.
     */
    private String extraParams = "";
    private String extraArgs = "";

    public void setExtraParameters(String params, String args) {
        this.extraParams = params;
        this.extraArgs = args;
    }

    public String kernelParams() {
        return KERNEL_PARAMS + this.extraParams;
    }

    public String kernelArgs() {
        return KERNEL_ARGS + this.extraArgs;
    }

    /**
     * Inline-expansion size at or above which a sub-graph is given its own function.
     *
     * <p>Bounds the emitted source: a function body inlines only children that stayed under the
     * threshold, so each body is at most about {@code 1 + children * (threshold - 1)} nodes, and
     * there is one body per distinct shape. Lower splits more aggressively and produces more,
     * smaller functions; higher leaves more inlined. Tunable without a rebuild because the only
     * way to tell what a driver's compiler prefers is to try it.
     */
    private static final int OUTLINE_THRESHOLD =
            Integer.getInteger("c2me.gpu.outlineThreshold", 8);

    /**
     * Marks generated functions {@code noinline}.
     *
     * <p>Off by default: the driver's inliner usually makes better throughput decisions than we
     * can, and the calls are pure arithmetic with no side effects. It exists because outlining
     * only bounds what we hand the compiler, not what the compiler does next -- if it inlines
     * everything back we are returned to the single enormous function this is meant to avoid,
     * and this is the switch that settles that by experiment rather than by argument.
     */
    private static final boolean OUTLINE_NOINLINE =
            Boolean.getBoolean("c2me.gpu.outlineNoInline");

    /**
     * Function bodies under construction, outermost first.
     *
     * <p>A stack because emitting one function's body reaches nodes that become functions of
     * their own, so several are open at once. Statements always go to the innermost.
     */
    private final List<StringBuilder> bodies = new ObjectArrayList<>();

    /** Completed function definitions, in dependency order: a callee finishes before its caller. */
    private final StringBuilder functions = new StringBuilder();

    /**
     * Common-subexpression bindings, one map per open lexical scope.
     *
     * <p>A stack rather than a single map, and that matters for correctness rather than tidiness.
     * A node first emitted inside a branch declares its variable inside that branch. Reusing the
     * binding from a sibling branch would reference a variable that is both out of scope and,
     * at runtime, never assigned -- the sibling branch is the one that did not execute. Scopes
     * are popped on leaving a branch so those bindings simply stop being visible.
     */
    private final List<Scope> scopes = new ObjectArrayList<>();

    /**
     * @param barrier true if lookups must not see through this scope to the ones below it
     */
    private record Scope(Map<NodeKey, String> bindings, boolean barrier) {
        Scope(boolean barrier) {
            this(new Object2ObjectLinkedOpenHashMap<>(), barrier);
        }
    }

    /**
     * The integer expressions the current position is read from, innermost last.
     *
     * <p>Normally the kernel arguments. A {@code flat_cache} evaluates its contents at a
     * quart-aligned position instead of the one being sampled, so it pushes substitutes here
     * for the duration.
     */
    private final List<String[]> coordinates = new ObjectArrayList<>();

    {
        this.bodies.add(new StringBuilder());
        this.scopes.add(new Scope(false));
        this.coordinates.add(new String[]{"c2me_x", "c2me_y", "c2me_z"});
    }

    private final CLNoiseTable noiseTable = new CLNoiseTable();
    private final CLBlendedTable blendedTable = new CLBlendedTable();
    private final it.unimi.dsi.fastutil.ints.IntArrayList simplexPerms =
            new it.unimi.dsi.fastutil.ints.IntArrayList();
    private final java.util.Map<Object, Integer> simplexIndices = new java.util.IdentityHashMap<>();
    private int nextVar = 0;

    /** Noise state referenced by this graph, uploaded alongside the compiled kernel. */
    public CLNoiseTable noiseTable() {
        return this.noiseTable;
    }

    public CLBlendedTable blendedTable() {
        return this.blendedTable;
    }

    /** SimplexNoise permutation tables, 512 ints each, indexed by end-islands entry. */
    public int[] simplexPermutations() {
        return this.simplexPerms.toIntArray();
    }

    /**
     * Emits an end-islands sample.
     *
     * <p>SimplexNoise keeps a 512-entry int permutation table, unlike ImprovedNoise's 256
     * bytes, so it gets its own buffer rather than sharing one.
     */
    public String sampleEndIslands(Object endIslandsFunction, int[] permutation) {
        Integer existing = this.simplexIndices.get(endIslandsFunction);
        int index;
        if (existing != null) {
            index = existing;
        } else {
            index = this.simplexPerms.size() / 512;
            for (int v : permutation) this.simplexPerms.add(v);
            this.simplexIndices.put(endIslandsFunction, index);
        }
        return declare("endisl", "c2me_end_islands(c2me_simplex_perm + " + (index * 512)
                + ", " + coordinate(AXIS_X) + ", " + coordinate(AXIS_Z) + ")");
    }

    /** Emits a BlendedNoise sample at the current block position. */
    public String sampleBlended(net.minecraft.world.level.levelgen.synth.BlendedNoise noise) {
        int index = this.blendedTable.intern(noise);
        return declare("blended", "c2me_blended_noise(" + index
                + ", c2me_blend_desc, c2me_blend_perms, c2me_blend_masks, c2me_blend_doubles, "
                + coordinate(AXIS_X) + ", " + coordinate(AXIS_Y) + ", "
                + coordinate(AXIS_Z) + ")");
    }

    /**
     * Emits a call sampling {@code noise} at the given coordinate expressions.
     *
     * <p>The noise index is baked into the source but the state is not, so the source stays a
     * function of the graph shape alone and remains cacheable across worlds.
     */
    public String sampleNoise(net.minecraft.world.level.levelgen.synth.NormalNoise noise,
                              String x, String y, String z) {
        int index = this.noiseTable.intern(noise);
        return declare("noise", "c2me_noise_at(" + index
                + ", c2me_noise_desc, c2me_noise_perms, c2me_noise_masks, c2me_noise_doubles, "
                + x + ", " + y + ", " + z + ")");
    }

    /**
     * Identity for common-subexpression elimination and for outlining.
     *
     * <p>Uses the AST's {@code relaxedEquals}/{@code relaxedHashCode}, which compare structure
     * while treating data the JVM backend would hold in a field as equal by type. Checked
     * against the four node types this backend bakes an index into the source for -- shifted
     * noise, weird-scaled sampler, blended noise and end islands -- and all four do compare
     * their sampler, so two nodes equal under this key really do generate identical code.
     */
    private record NodeKey(AstNode node) {
        @Override
        public boolean equals(Object o) {
            return o instanceof NodeKey && this.node.relaxedEquals(((NodeKey) o).node);
        }

        @Override
        public int hashCode() {
            return this.node.relaxedHashCode();
        }
    }

    public String nextVar(String prefix) {
        return "c2me_" + prefix + "_" + (this.nextVar++);
    }

    /** Variable already holding this node's value in some open scope, or null. */
    public String lookup(AstNode node) {
        NodeKey key = new NodeKey(node);
        for (int i = this.scopes.size() - 1; i >= 0; i--) {
            Scope scope = this.scopes.get(i);
            String var = scope.bindings().get(key);
            if (var != null) return var;
            if (scope.barrier()) return null;
        }
        return null;
    }

    public void remember(AstNode node, String var) {
        this.scopes.get(this.scopes.size() - 1).bindings().put(new NodeKey(node), var);
    }

    /** Opens a lexical scope; bindings made after this are discarded by {@link #popScope()}. */
    public void pushScope() {
        this.scopes.add(new Scope(false));
    }

    public void popScope() {
        this.scopes.remove(this.scopes.size() - 1);
    }

    public static final int AXIS_X = 0;
    public static final int AXIS_Y = 1;
    public static final int AXIS_Z = 2;

    /** Integer expression for the axis currently being sampled. */
    public String coordinate(int axis) {
        return this.coordinates.get(this.coordinates.size() - 1)[axis];
    }

    /**
     * Evaluates what follows at a different position.
     *
     * <p>Opens a barrier scope as well as substituting, and the barrier is the whole point:
     * a value computed from the outer position is not the same value here, so reusing it would
     * be wrong. Common-subexpression elimination therefore starts fresh inside, and picks up
     * again from the outer bindings once {@link #popCoordinates()} restores the position.
     *
     * <p>Outlined functions are exempt, deliberately: they take the position as parameters
     * rather than capturing it, so calling one with substituted arguments computes the value at
     * the substituted position. That is the sharing this barrier used to forbid.
     */
    public void pushCoordinates(String x, String y, String z) {
        this.coordinates.add(new String[]{x, y, z});
        this.scopes.add(new Scope(true));
    }

    public void popCoordinates() {
        this.coordinates.remove(this.coordinates.size() - 1);
        this.scopes.remove(this.scopes.size() - 1);
    }

    private StringBuilder body() {
        return this.bodies.get(this.bodies.size() - 1);
    }

    /** Declares a new scalar variable initialised to {@code expr} and returns its name. */
    public String declare(String prefix, String expr) {
        String var = nextVar(prefix);
        body().append("    C2ME_REAL ").append(var).append(" = ").append(expr).append(";\n");
        return var;
    }

    public String declareFloat(String prefix, String expr) {
        String var = nextVar(prefix);
        body().append("    float ").append(var).append(" = ").append(expr).append(";\n");
        return var;
    }

    public void append(String statement) {
        body().append("    ").append(statement).append("\n");
    }

    // --- outlining ---------------------------------------------------------------------------

    /** Sub-graph shapes chosen for outlining, or null before {@link #planOutlining} runs. */
    private Set<NodeKey> outlinePlan = null;

    /** Names of the functions already emitted, by shape. */
    private final Map<NodeKey, String> outlinedFunctions = new HashMap<>();

    /** Emission order, used for the forward declarations. */
    private final List<String> outlinedNames = new ObjectArrayList<>();

    private int distinctShapes = 0;

    /**
     * Chooses which sub-graphs of {@code root} become their own functions.
     *
     * <p>Bottom-up over distinct shapes. A node's cost is its inline-expansion size counting each
     * child at the child's <i>effective</i> cost -- one if the child was outlined, its own
     * expansion otherwise. A node at or above {@link #OUTLINE_THRESHOLD} is outlined and
     * thereafter counts as one to its parents, which is what keeps the total bounded: every body
     * is small, and there is one body per shape rather than one per occurrence.
     *
     * <p>Optional. Without it nothing is outlined and emission behaves exactly as it did before,
     * which keeps the small synthetic graphs in the parity harness generating readable kernels.
     */
    public void planOutlining(AstNode root) {
        planOutlining(root, OUTLINE_THRESHOLD);
    }

    /**
     * Plans outlining across several roots at once, sharing one cost map and one plan.
     *
     * <p>The sharing is the point, not a convenience: the interpolator graphs of one dimension
     * are cut from the same router, so a sub-graph reached from several roots is planned once
     * and its function emitted once, where separate programs would each carry their own copy.
     */
    public void planOutlining(List<AstNode> roots) {
        Map<NodeKey, Integer> costs = new HashMap<>();
        Set<NodeKey> plan = new HashSet<>();
        for (AstNode root : roots) {
            cost(root, costs, plan, OUTLINE_THRESHOLD);
        }
        for (AstNode root : roots) {
            plan.remove(new NodeKey(root));
        }
        this.outlinePlan = plan;
        this.distinctShapes = costs.size();
    }

    /**
     * As {@link #planOutlining(AstNode)}, at an explicit threshold.
     *
     * <p>Exists for the parity harness, whose graphs are small enough that the production
     * threshold would outline nothing and leave the whole mechanism untested.
     */
    public void planOutlining(AstNode root, int threshold) {
        Map<NodeKey, Integer> costs = new HashMap<>();
        Set<NodeKey> plan = new HashSet<>();
        cost(root, costs, plan, threshold);
        // The root itself is emitted into the kernel body, so outlining it would only add a
        // function whose sole caller is the kernel.
        plan.remove(new NodeKey(root));
        this.outlinePlan = plan;
        this.distinctShapes = costs.size();
    }

    private static int cost(AstNode node, Map<NodeKey, Integer> costs, Set<NodeKey> plan,
                            int threshold) {
        NodeKey key = new NodeKey(node);
        Integer known = costs.get(key);
        if (known != null) return known;

        int raw = 1;
        for (AstNode child : node.getChildren()) {
            raw += cost(child, costs, plan, threshold);
        }

        int effective;
        if (raw >= threshold) {
            plan.add(key);
            effective = 1;
        } else {
            effective = raw;
        }
        costs.put(key, effective);
        return effective;
    }

    /** True if {@code node} should be emitted as a call rather than inlined. */
    public boolean shouldOutline(AstNode node) {
        return this.outlinePlan != null && this.outlinePlan.contains(new NodeKey(node));
    }

    // --- branchless evaluation ---------------------------------------------------------------

    /**
     * How much work a sub-graph is worth at run time, above which a branch is kept.
     *
     * <p>The unit is "one arithmetic node", with a noise sample counted as {@link #NOISE_WEIGHT}
     * because that is roughly what it costs relative to an add. The default admits a few dozen
     * FLOPs and no noise at all.
     */
    private static final int BRANCHLESS_BUDGET =
            Integer.getInteger("c2me.gpu.branchlessBudget", 24);

    /** A noise sample against one arithmetic node. Order-of-magnitude, not a measurement. */
    private static final int NOISE_WEIGHT = 60;

    private final Map<NodeKey, Integer> weights = new HashMap<>();

    /**
     * Whether {@code node} is cheap enough to evaluate speculatively.
     *
     * <p>This is the question a branch answers on a CPU and asks on a GPU. A wavefront that
     * disagrees about which side of a branch it is on runs both sides anyway, with the idle lanes
     * masked off -- so a branch guarding cheap arithmetic costs the work it was meant to save
     * *plus* the divergence. Computing both sides and selecting is then strictly better.
     *
     * <p>It inverts once the arm gets expensive. A branch around a noise sample really does skip
     * the sample for the lanes that do not need it, and terrain graphs put noise inside branches
     * constantly, so the rule has to be a budget rather than a preference.
     *
     * <p>Deliberately measured on the sub-graph's full expansion, not on what will be emitted:
     * outlining turns a large arm into a single call, which is small to emit and just as
     * expensive to run. Judging by emitted size would call every outlined arm cheap.
     */
    public boolean isCheap(AstNode node) {
        return weight(node) <= BRANCHLESS_BUDGET;
    }

    private int weight(AstNode node) {
        NodeKey key = new NodeKey(node);
        Integer known = this.weights.get(key);
        if (known != null) return known;
        int total = node instanceof com.ishland.c2me.opts.dfc.common.ast.noise.GenericShiftedNoiseNode
                || node instanceof com.ishland.c2me.opts.dfc.common.ast.noise.DFTWeirdScaledSamplerNode
                || node instanceof com.ishland.c2me.opts.dfc.common.ast.misc.InterpolatedNoiseSamplerNode
                || node instanceof com.ishland.c2me.opts.dfc.common.ast.misc.EndIslandsNode
                ? NOISE_WEIGHT : 1;
        for (AstNode child : node.getChildren()) {
            total += weight(child);
            if (total > NOISE_WEIGHT * 64) break;  // already far past any budget
        }
        this.weights.put(key, total);
        return total;
    }

    /** Name of the function for {@code node}, or null if it has not been emitted yet. */
    public String outlinedFunction(AstNode node) {
        return this.outlinedFunctions.get(new NodeKey(node));
    }

    /**
     * Opens a new function body. Statements emitted after this go into it, at the sample
     * position named by the function's own parameters.
     *
     * <p>The name is registered before the body is emitted, so a shape reached again while its
     * own body is being built resolves to a call rather than recursing. Density-function graphs
     * are acyclic and it should not arise, but a generator that loops for ever on a malformed
     * graph is a bad failure mode to leave available.
     */
    public String beginFunction(AstNode node) {
        String name = "c2me_fn_" + this.outlinedNames.size();
        this.outlinedFunctions.put(new NodeKey(node), name);
        this.outlinedNames.add(name);
        this.bodies.add(new StringBuilder());
        // A barrier, because nothing the caller declared is in scope here.
        this.scopes.add(new Scope(true));
        this.coordinates.add(new String[]{"c2me_x", "c2me_y", "c2me_z"});
        return name;
    }

    /**
     * Discards the open function body without emitting it, undoing {@link #beginFunction}.
     *
     * <p>For the case where emission throws part-way -- an unsupported node, most likely. The
     * generation as a whole is abandoned when that happens, but a half-built frame left on the
     * stack would silently redirect every later statement into a body nobody will emit, so it is
     * unwound rather than left for the exception to carry away.
     */
    public void abortFunction(AstNode node) {
        this.bodies.remove(this.bodies.size() - 1);
        this.scopes.remove(this.scopes.size() - 1);
        this.coordinates.remove(this.coordinates.size() - 1);
        this.outlinedNames.remove(this.outlinedNames.size() - 1);
        this.outlinedFunctions.remove(new NodeKey(node));
    }

    /** Closes the open function body, returning {@code result} from it. */
    public void endFunction(String name, String result) {
        StringBuilder finished = this.bodies.remove(this.bodies.size() - 1);
        this.scopes.remove(this.scopes.size() - 1);
        this.coordinates.remove(this.coordinates.size() - 1);
        this.functions.append(signature(name)).append(" {\n")
                .append(finished)
                .append("    return ").append(result).append(";\n}\n\n");
    }

    private String signature(String name) {
        String attr = OUTLINE_NOINLINE ? "__attribute__((noinline)) " : "";
        return attr + "static C2ME_REAL " + name + "(" + kernelParams() + ")";
    }

    /** A call to {@code name} evaluating at the position currently being sampled. */
    public String callOutlined(String name) {
        return name + "(" + coordinate(AXIS_X) + ", " + coordinate(AXIS_Y) + ", "
                + coordinate(AXIS_Z) + ", " + kernelArgs() + ")";
    }

    public int outlinedFunctionCount() {
        return this.outlinedNames.size();
    }

    /** Distinct sub-graph shapes seen by {@link #planOutlining}, zero if it did not run. */
    public int distinctShapeCount() {
        return this.distinctShapes;
    }

    // --- constant tables ---------------------------------------------------------------------

    /**
     * File-scope declarations emitted ahead of everything else.
     *
     * <p>Spline tables live here rather than in a buffer, because a spline's control points come
     * from the datapack and not from the world seed -- the same table for every world with the
     * same terrain definition. Putting them in the source therefore does not make the source
     * seed-unique, which is the thing a buffer would exist to avoid, and it saves plumbing one
     * through the kernel arguments.
     */
    private final StringBuilder preamble = new StringBuilder();

    private final Map<String, String> internedTables = new HashMap<>();

    /**
     * Emits {@code values} once as a {@code __constant} array and returns its name.
     *
     * <p>Identical tables are shared: terrain definitions repeat the same spline in many places,
     * and a graph that mentions one a hundred times should carry one copy of it.
     */
    public String internTable(String prefix, float[] values) {
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) literal.append(", ");
            literal.append(CLKernelGen.fLiteral(values[i]));
        }
        String body = literal.toString();
        String existing = this.internedTables.get(body);
        if (existing != null) return existing;

        String name = "c2me_" + prefix + "_tab_" + this.internedTables.size();
        this.preamble.append("__constant const float ").append(name)
                .append("[] = { ").append(body).append(" };\n");
        this.internedTables.put(body, name);
        return name;
    }

    // --- multi-root emission -----------------------------------------------------------------

    /**
     * Emits every root into ONE function body, results written to an output array.
     *
     * <p>One shared frame, deliberately, and it is the whole design: the roots of one dimension
     * are cut from the same router, and measured on Amarena they overlap so heavily that
     * evaluating them separately computes 2.8x the function work each position actually needs.
     * In a shared frame the memoisation sees a node the previous root already produced and
     * reuses its variable, so each shared sub-graph is evaluated once per position for all
     * roots together. (The earlier design -- one function per root plus a dispatch switch --
     * had the parallelism but paid the recomputation; this trades one work item per (graph,
     * position) pair for one per position doing all graphs, which at the batch sizes the
     * coalescer now produces is parallelism to spare.)
     *
     * <p>The signature is {@code static void name(<params>, C2ME_REAL* c2me_out)} with one slot
     * per root, written in root order.
     */
    public void emitRootsFused(List<AstNode> roots, String name,
                               java.util.function.Function<AstNode, String> emit) {
        this.bodies.add(new StringBuilder());
        this.scopes.add(new Scope(true));
        this.coordinates.add(new String[]{"c2me_x", "c2me_y", "c2me_z"});
        for (int i = 0; i < roots.size(); i++) {
            String result = emit.apply(roots.get(i));
            append("c2me_out[" + i + "] = " + result + ";");
        }
        StringBuilder finished = this.bodies.remove(this.bodies.size() - 1);
        this.scopes.remove(this.scopes.size() - 1);
        this.coordinates.remove(this.coordinates.size() - 1);
        this.functions.append("static void ").append(name).append("(").append(kernelParams())
                .append(", C2ME_REAL* c2me_out) {\n")
                .append(finished)
                .append("}\n\n");
    }

    /**
     * Assembles the fused translation unit: constant tables, a {@code C2ME_GRAPHS} define the
     * batch kernel sizes its private result array with, the functions, and nothing else -- the
     * fused root function emitted by {@link #emitRootsFused} is the entry point.
     */
    public String assembleFused(int graphs) {
        StringBuilder out = new StringBuilder();
        out.append("#define C2ME_GRAPHS ").append(graphs).append("\n\n");
        out.append(this.preamble);
        if (this.preamble.length() > 0) out.append('\n');
        for (String name : this.outlinedNames) {
            out.append(signature(name)).append(";\n");
        }
        if (!this.outlinedNames.isEmpty()) out.append('\n');
        out.append(this.functions);
        return out.toString();
    }

    /**
     * The whole generated translation unit: constant tables, then the generated functions, then
     * {@code functionName} returning {@code result}.
     *
     * <p>The single place source is assembled. It used to be spelled out at each of the four call
     * sites, which is how three of them came to be missing the constant-table preamble that the
     * spline work introduced -- a kernel referring to tables it never declared, which would have
     * failed to build and dropped that graph silently back to the CPU. One method means a new
     * section cannot be added to some callers and forgotten in others.
     */
    public String assemble(String functionName, String result) {
        StringBuilder out = new StringBuilder();
        out.append(this.preamble);
        if (this.preamble.length() > 0) out.append('\n');
        // Forward declarations ahead of the definitions. Bodies are appended callee-first so
        // they are already ordered, but a prototype block costs nothing and removes the
        // question entirely.
        for (String name : this.outlinedNames) {
            out.append(signature(name)).append(";\n");
        }
        if (!this.outlinedNames.isEmpty()) out.append('\n');
        out.append(this.functions);
        out.append("C2ME_REAL ").append(functionName).append("(").append(kernelParams())
                .append(") {\n")
                .append(this.bodies.get(0))
                .append("    return ").append(result).append(";\n}\n");
        return out.toString();
    }

    /** The kernel-level body only; {@link #assemble} is what callers building source want. */
    public String getBody() {
        return this.bodies.get(0).toString();
    }
}
