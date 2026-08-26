/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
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

package com.ishland.c2me.notickvd.common;

public interface ChunkLevelManagerExtension {

    /**
     * Hands this DistanceManager the NoTickSystem for the ChunkMap that owns it.
     *
     * <p>Upstream builds it inside the DistanceManager constructor, reading the owner out of the
     * inner class's compiler-generated outer reference. That cannot be done here: Mixin's
     * annotation processor refuses to bind an @Accessor to a synthetic field, and even shadowing
     * it would be too late -- ChunkMap$DistanceManager passes its owner to super(), so the base
     * constructor this mixin injects into returns before the subclass has stored anything.
     *
     * <p>So the direction is reversed. ChunkMap constructs the NoTickSystem once it exists and
     * pushes it in. Nothing reads it before then; the first use is a player entering a chunk.
     */
    void c2me$setNoTickSystem(Object noTickSystem);

    long c2me$getPendingLoadsCount();

    void c2me$closeNoTickVD();

}
