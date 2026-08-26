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

package com.ishland.c2me.notickvd.common.iterators;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.Util;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class TestIterators {

    private static final int RADIUS = 256;

    /*
     * Upstream boots SharedConstants and Bootstrap here. That is not needed and does not work:
     * Forge's SharedConstants.tryDetectVersion fails outside a launched game (NoSuchMethodException
     * from its reflective version lookup), and these tests do not need it -- SpiralIterator and
     * ChunkIterator are arithmetic over ChunkPos, which touches no registry.
     */

    @Test
    public void testSpiral() {
        SpiralIterator iterator = new SpiralIterator(0, 0, RADIUS);
        ObjectSet<ChunkPos> chunks = new ObjectLinkedOpenHashSet<>((int) iterator.total());
        while (iterator.hasNext()) {
            chunks.add(iterator.next());
        }
        if (iterator.total() != chunks.size()) {
            for (int x = -RADIUS; x <= RADIUS; x++) {
                for (int z = -RADIUS; z <= RADIUS; z++) {
                    if (!chunks.contains(new ChunkPos(x, z))) {
                        System.out.println(String.format("%d %d", x, z));
                    }
                }
            }
            Assertions.fail();
        }
        for (ChunkPos chunk : chunks) {
            Assertions.assertTrue(iterator.isInRange(chunk.x, chunk.z));
        }
    }

    @AfterAll
    public static void teardown() {
        Util.shutdownExecutors();
    }

}
