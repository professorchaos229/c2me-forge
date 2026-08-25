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

package com.ishland.c2me.rewrites.chunksystem.common.compat;

import java.util.Arrays;
import java.util.function.Consumer;

/**
 * A square of values addressed by absolute chunk coordinates.
 *
 * <p>Minecraft 1.21 calls this {@code StaticCache2D} and the chunk system is written against it;
 * 1.20.1 has nothing of the kind. It is a bounded 2D array with a getter, so reimplementing it
 * is cheaper than rewriting the eleven places that use it -- and keeping the shape means those
 * places stay recognisable against upstream when this is rebased.
 *
 * <p>Out-of-range access throws rather than returning null. The callers use it to reach chunks
 * they have already established are loaded and at the required status, so a miss is a scheduling
 * bug, and the useful behaviour is to say so immediately rather than to hand back a null that
 * surfaces somewhere else.
 */
public final class BoundedRegionArray<T> {

    private final int centerX;
    private final int centerZ;
    private final int radius;
    private final int side;
    private final Object[] values;

    private BoundedRegionArray(int centerX, int centerZ, int radius, Object[] values) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.radius = radius;
        this.side = radius * 2 + 1;
        this.values = values;
    }

    /** Fills the square of {@code radius} chunks around ({@code centerX}, {@code centerZ}). */
    public static <T> BoundedRegionArray<T> create(int centerX, int centerZ, int radius,
                                                   Factory<T> factory) {
        int side = radius * 2 + 1;
        Object[] values = new Object[side * side];
        int at = 0;
        for (int x = centerX - radius; x <= centerX + radius; x++) {
            for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                values[at++] = factory.create(x, z);
            }
        }
        return new BoundedRegionArray<>(centerX, centerZ, radius, values);
    }

    @FunctionalInterface
    public interface Factory<T> {
        T create(int x, int z);
    }

    @SuppressWarnings("unchecked")
    public T get(int x, int z) {
        int dx = x - this.centerX + this.radius;
        int dz = z - this.centerZ + this.radius;
        if (dx < 0 || dz < 0 || dx >= this.side || dz >= this.side) {
            throw new IndexOutOfBoundsException(
                    "chunk (" + x + ", " + z + ") is outside the region of radius " + this.radius
                            + " around (" + this.centerX + ", " + this.centerZ + ")");
        }
        return (T) this.values[dx * this.side + dz];
    }

    @SuppressWarnings("unchecked")
    public void forEach(Consumer<T> consumer) {
        for (Object value : this.values) {
            consumer.accept((T) value);
        }
    }

    public int getRadius() {
        return this.radius;
    }

    @Override
    public String toString() {
        return "BoundedRegionArray[" + this.centerX + ", " + this.centerZ + " r=" + this.radius
                + " " + Arrays.toString(this.values) + "]";
    }
}
