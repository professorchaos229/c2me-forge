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

package com.ishland.c2me.opts.dfc.common.gen;

import com.google.common.collect.MapMaker;
import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ducks.IFastCacheLike;

import java.util.Map;

/**
 * What each cache-like density function was compiled from.
 *
 * <p>The graph is unrecoverable from the finished product. Compilation turns a
 * {@code CacheLikeNode} into a {@code SubCompiledDensityFunction} holding two method handles,
 * and the marker is rebuilt around it, so from a running world the cache and its contents are
 * bytecode pointing at each other. Even the blending fallback is no help: the emitter passes
 * the cache-like itself, so following it leads straight back where it started.
 *
 * <p>Nothing in the JVM backend needs the graph again. Another backend does: the OpenCL one
 * generates a kernel for the inside of an {@code interpolated} marker, and can only do that from
 * the AST. Recording it here costs a map entry per cache and keeps that knowledge in the module
 * that has it, rather than making the other one reconstruct what was thrown away.
 *
 * <p>Keys are identity-based and weak: a marker belongs to one dimension's compiled router, and
 * when that goes so should this.
 */
public final class CacheLikeAsts {

    private static final Map<IFastCacheLike, AstNode> ASTS = new MapMaker().weakKeys().makeMap();

    private CacheLikeAsts() {
    }

    /** Called while compiling, once per cache-like in the graph. */
    public static void record(IFastCacheLike cacheLike, AstNode delegate) {
        if (cacheLike != null && delegate != null) {
            ASTS.put(cacheLike, delegate);
        }
    }

    /** The graph inside {@code cacheLike}, or null if it was not compiled here. */
    public static AstNode get(IFastCacheLike cacheLike) {
        return cacheLike == null ? null : ASTS.get(cacheLike);
    }

    /**
     * Carries a recorded graph onto a copy of the cache-like it came from.
     *
     * <p>Markers are records, so replacing a marker's contents makes a new marker, and each
     * chunk that maps the router makes its own. Without this the recorded graph would be
     * attached to an object nothing holds a reference to any more, and the association would be
     * lost on the first copy.
     */
    public static void inherit(IFastCacheLike from, IFastCacheLike to) {
        AstNode ast = get(from);
        if (ast != null) record(to, ast);
    }
}
