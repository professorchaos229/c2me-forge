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

import java.util.List;
import java.util.Map;

/**
 * Accumulates the body of one generated OpenCL C function while an AST graph is walked.
 *
 * <p>Emission is expression-oriented: every node yields the name of a variable holding its
 * value, and statements are appended in evaluation order. Because a density-function graph is
 * a DAG rather than a tree -- vanilla's routers reuse the same sub-function many times -- each
 * distinct node is emitted once and its variable reused. Without that, a real overworld router
 * expands into an unusably large kernel.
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

    private final StringBuilder body = new StringBuilder();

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
        this.scopes.add(new Scope(false));
        this.coordinates.add(new String[]{"c2me_x", "c2me_y", "c2me_z"});
    }
    private final List<float[]> constantPool = new ObjectArrayList<>();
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
     * Identity for common-subexpression elimination.
     *
     * <p>Uses the AST's {@code relaxedEquals}/{@code relaxedHashCode}, which compare structure
     * while treating node-held data (noise samplers and the like) as equal by type. That is the
     * right notion here: two structurally identical nodes generate identical code, and the data
     * they differ by is uploaded separately rather than baked into the kernel.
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
     */
    public void pushCoordinates(String x, String y, String z) {
        this.coordinates.add(new String[]{x, y, z});
        this.scopes.add(new Scope(true));
    }

    public void popCoordinates() {
        this.coordinates.remove(this.coordinates.size() - 1);
        this.scopes.remove(this.scopes.size() - 1);
    }

    /** Declares a new scalar variable initialised to {@code expr} and returns its name. */
    public String declare(String prefix, String expr) {
        String var = nextVar(prefix);
        this.body.append("    C2ME_REAL ").append(var).append(" = ").append(expr).append(";\n");
        return var;
    }

    public String declareFloat(String prefix, String expr) {
        String var = nextVar(prefix);
        this.body.append("    float ").append(var).append(" = ").append(expr).append(";\n");
        return var;
    }

    public void append(String statement) {
        this.body.append("    ").append(statement).append("\n");
    }

    /**
     * Interns a float array into the kernel's constant buffer, returning its element offset.
     *
     * <p>Splines and noise amplitude tables are per-graph data that would bloat the source if
     * emitted as literals, and would defeat the shader cache by making the source unique per
     * world seed.
     */
    public int internConstants(float[] values) {
        int offset = 0;
        for (float[] existing : this.constantPool) {
            offset += existing.length;
        }
        this.constantPool.add(values);
        return offset;
    }

    public float[] buildConstantPool() {
        int total = 0;
        for (float[] chunk : this.constantPool) {
            total += chunk.length;
        }
        float[] out = new float[total];
        int at = 0;
        for (float[] chunk : this.constantPool) {
            System.arraycopy(chunk, 0, out, at, chunk.length);
            at += chunk.length;
        }
        return out;
    }

    public String getBody() {
        return this.body.toString();
    }
}
