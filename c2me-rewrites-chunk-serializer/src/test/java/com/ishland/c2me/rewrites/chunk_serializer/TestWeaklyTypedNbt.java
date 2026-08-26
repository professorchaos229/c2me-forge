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

package com.ishland.c2me.rewrites.chunk_serializer;

import com.ishland.c2me.rewrites.chunk_serializer.common.NbtWriter;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Random;

public class TestWeaklyTypedNbt {

    @Test
    public void test() {
        Random rand = new Random();

        CompoundTag root = new CompoundTag();
        ListTag theList = new ListTag();
        theList.add(ByteTag.of((byte) rand.nextInt(Byte.MAX_VALUE)));
        theList.add(ShortTag.of((short) rand.nextInt(Short.MAX_VALUE)));
        theList.add(IntTag.of(rand.nextInt()));
        theList.add(LongTag.of(rand.nextLong()));
        theList.add(FloatTag.of(rand.nextFloat()));
        theList.add(DoubleTag.of(rand.nextDouble()));
        byte[] bytes = new byte[4096];
        rand.nextBytes(bytes);
        theList.add(new ByteArrayTag(bytes));
        theList.add(StringTag.of("Something"));
        theList.add(new ListTag(List.of(StringTag.of("a"), StringTag.of("bbbb"))));
        theList.add(new CompoundTag(Map.of()));
        theList.add(new CompoundTag(Map.of("a", StringTag.of("b"))));
        theList.add(new CompoundTag(Map.of("", StringTag.of("c"))));
        int[] ints = new int[1024];
        for (int i = 0; i < ints.length; i++) {
            ints[i] = rand.nextInt();
        }
        theList.add(new IntArrayTag(ints));
        long[] longs = new long[1024];
        for (int i = 0; i < longs.length; i++) {
            longs[i] = rand.nextLong();
        }
        theList.add(new LongArrayTag(longs));
        root.put("smth", theList);

        NbtWriter writer = new NbtWriter();
        writer.start(Tag.COMPOUND_TYPE);
        writer.getVisitor().visitCompound(root);
        byte[] serialized = writer.toByteArray();
        writer.release();

        CompoundTag deserialized;
        try (final DataInputStream in = new DataInputStream(new ByteArrayInputStream(serialized))) {
            deserialized = NbtIo.readCompound(in);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        Assertions.assertEquals(root, deserialized);
    }

}
