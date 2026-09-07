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
import com.ishland.c2me.opts.dfc.common.ast.AstTransformer;

/**
 * The value of an {@code interpolated} density function at the block being filled.
 *
 * <p>An interpolated function is not a function of one position -- it is a trilinear blend of
 * the values at the eight corners of the cell around the position -- which is why the emitter
 * refuses the marker itself. The block-fill kernel has already done that blend for every
 * interpolator of the chunk by the time the outer graph runs, and hands the results in as an
 * array; this node names one slot of it. Which slot is decided when the program is built, so
 * that the host uploads the corner grids in the same order.
 */
public final class InterpolatedGridNode implements AstNode {

    private final int index;

    public InterpolatedGridNode(int index) {
        if (index < 0) throw new IllegalArgumentException("index " + index);
        this.index = index;
    }

    public int index() {
        return this.index;
    }

    @Override
    public AstNode[] getChildren() {
        return new AstNode[0];
    }

    @Override
    public AstNode transform(AstTransformer transformer) {
        return transformer.transform(this);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof InterpolatedGridNode that && that.index == this.index;
    }

    @Override
    public int hashCode() {
        return 0x1e7e4a1d ^ this.index;
    }

    @Override
    public boolean relaxedEquals(AstNode o) {
        return this.equals(o);
    }

    @Override
    public int relaxedHashCode() {
        return this.hashCode();
    }

    @Override
    public String toString() {
        return "InterpolatedGrid[" + this.index + "]";
    }
}
