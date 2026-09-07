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

package com.ishland.c2me.opts.chunkio.mixin.fast_section_nbt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.stream.LongStream;

/**
 * Writes a section's block states and biomes to NBT without going through their codecs.
 *
 * <p>Vanilla encodes each of a chunk's 24 sections twice through DataFixerUpper: the
 * container is packed into a palette and a bit array, then a record codec builds the tag one
 * field at a time -- every palette entry a {@code BlockState} codec run of its own, every
 * property boxed through {@code DataResult}. Saving a generated chunk was 6.4% of all worldgen
 * CPU, and codec encoding was more than half of it.
 *
 * <p>The tag has two fields. {@code palette} is the list of entries in the order the pack
 * produced them, each written the way the codec writes it: a block state as
 * {@code NbtUtils.writeBlockState} spells it -- name, and properties when there are any -- and a
 * biome as its registry key. {@code data} is the packed long array, present exactly when the
 * pack produced one. Same tag, built directly.
 *
 * <p>Anything unexpected -- other ops, a biome with no registry key -- goes to the codec.
 */
@Mixin(ChunkSerializer.class)
public abstract class MixinChunkSerializer {

    @Shadow @Final private static Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC;

    @WrapOperation(
            method = "write",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/serialization/Codec;encodeStart(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;",
                    remap = false))
    private static DataResult<?> c2me$encodeSectionDirectly(Codec<?> codec, DynamicOps<?> ops, Object value,
                                                            Operation<DataResult<?>> original,
                                                            @Local(argsOnly = true) ServerLevel level) {
        if (ops == NbtOps.INSTANCE && value instanceof PalettedContainerRO<?> container) {
            Tag tag = codec == BLOCK_STATE_CODEC
                    ? c2me$encodeStates(container)
                    : c2me$encodeBiomes(container, level);
            if (tag != null) return DataResult.success(tag);
        }
        return original.call(codec, ops, value);
    }

    @SuppressWarnings("unchecked")
    private static Tag c2me$encodeStates(PalettedContainerRO<?> container) {
        PalettedContainerRO.PackedData<BlockState> packed = ((PalettedContainerRO<BlockState>) container)
                .pack(Block.BLOCK_STATE_REGISTRY, PalettedContainer.Strategy.SECTION_STATES);
        ListTag palette = new ListTag();
        for (BlockState state : packed.paletteEntries()) {
            palette.add(NbtUtils.writeBlockState(state));
        }
        return c2me$tag(palette, packed.storage());
    }

    @SuppressWarnings("unchecked")
    private static Tag c2me$encodeBiomes(PalettedContainerRO<?> container, ServerLevel level) {
        Registry<Biome> registry = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
        PalettedContainerRO.PackedData<Holder<Biome>> packed = ((PalettedContainerRO<Holder<Biome>>) container)
                .pack(registry.asHolderIdMap(), PalettedContainer.Strategy.SECTION_BIOMES);
        ListTag palette = new ListTag();
        for (Holder<Biome> holder : packed.paletteEntries()) {
            Optional<ResourceKey<Biome>> key = holder.unwrapKey();
            if (key.isEmpty()) return null;
            palette.add(StringTag.valueOf(key.get().location().toString()));
        }
        return c2me$tag(palette, packed.storage());
    }

    private static Tag c2me$tag(ListTag palette, Optional<LongStream> storage) {
        CompoundTag tag = new CompoundTag();
        tag.put("palette", palette);
        storage.ifPresent(longs -> tag.put("data", new LongArrayTag(longs.toArray())));
        return tag;
    }
}
