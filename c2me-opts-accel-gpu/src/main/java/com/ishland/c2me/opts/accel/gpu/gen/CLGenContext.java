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
                    + "__global const float* c2me_data, __global const int* c2me_offsets";

    private final StringBuilder body = new StringBuilder();
    private final Map<NodeKey, String> emitted = new Object2ObjectLinkedOpenHashMap<>();
    private final List<float[]> constantPool = new ObjectArrayList<>();
    private int nextVar = 0;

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

    /** Variable already holding this node's value, or null if it has not been emitted yet. */
    public String lookup(AstNode node) {
        return this.emitted.get(new NodeKey(node));
    }

    public void remember(AstNode node, String var) {
        this.emitted.put(new NodeKey(node), var);
    }

    /** Declares a new double variable initialised to {@code expr} and returns its name. */
    public String declare(String prefix, String expr) {
        String var = nextVar(prefix);
        this.body.append("    double ").append(var).append(" = ").append(expr).append(";\n");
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
