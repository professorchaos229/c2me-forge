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

package com.ishland.c2me.rewrites.chunksystem.common;

import java.util.concurrent.locks.ReentrantLock;

/**
 * A lock every write into a chunk's own bookkeeping takes -- heightmaps, post-processing
 * lists, block entities, entities -- when the features of neighbouring chunks are allowed to
 * run at the same time ({@code chunkSystem.featuresLockRadius} 0).
 *
 * <p>Under vanilla's 3x3 lock a chunk is written by one thread at a time by construction. With
 * the lock down to the chunk itself, two neighbours' features can write into the same chunk
 * concurrently; the block storage is serialised per section, and everything a block write
 * touches beside the storage is serialised here, per chunk. Reads stay unlocked, as in
 * vanilla: a block state is one reference and a heightmap cell one long, so a reader sees an
 * old or a new value and never a torn one.
 */
public interface IChunkWriteLock {

    ReentrantLock c2me$writeLock();
}
