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

package com.ishland.c2me.opts.accel.gpu.common.ducks;

import com.ishland.c2me.opts.accel.gpu.common.GpuFill;

/**
 * A NoiseChunk that may hold a GPU fill result for its chunk.
 *
 * <p>The result is normally prepared when interpolation starts and consumed block by block from
 * {@code getInterpolatedState}. The bulk write path wants it earlier and whole: it asks for the
 * result before vanilla's fill loop would begin, writes every section from it directly, and then
 * never starts interpolation at all.
 */
public interface IGpuFilledNoiseChunk {

    /**
     * Decides the chunk's blocks on the device if that has not been attempted yet, and returns
     * the result -- null when the chunk takes the CPU path. Idempotent: the device work happens
     * once per NoiseChunk however many times this is called.
     */
    GpuFill.Result c2me$prepareGpuFill();

    /** Drops the result once its blocks have been written; it is a chunk's worth of bytes. */
    void c2me$releaseGpuFill();

    /** The chunk's horizontal cell size in blocks, which the fill loop's iteration order follows. */
    int c2me$cellWidth();
}
