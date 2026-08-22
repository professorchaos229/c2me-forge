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

package com.ishland.c2me.base.common.network;

import com.ishland.c2me.base.common.C2MEConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import net.minecraftforge.network.NetworkEvent;

import java.util.function.BiConsumer;

/**
 * The client's requested render distance, sent to the server so it can serve chunks beyond the
 * vanilla cap.
 *
 * <p>Upstream models this as a Fabric {@code CustomPayload} with a {@code PacketCodec},
 * registered on both the configuration and play phases. Neither exists on 1.20.1 -- there is no
 * configuration phase, and the payload/codec API arrived in 1.20.5 -- so this is a Forge
 * {@link SimpleChannel} carrying the same single VarInt, registered for the play phase only.
 * The wire content is unchanged: one VarInt.
 */
public record ExtRenderDistance(int renderDistance) {

    public static final ResourceLocation ID =
            new ResourceLocation(C2MEConstants.MODID, C2MEConstants.EXT_RENDER_DISTANCE_ID);

    private static final String PROTOCOL_VERSION = "1";

    /**
     * Both sides accept a peer that does not have C2ME installed: the channel is optional, so a
     * vanilla or C2ME-less client simply never sends the packet and the server keeps vanilla
     * behaviour.
     */
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            ID,
            () -> PROTOCOL_VERSION,
            NetworkRegistry.ACCEPTVANILLA::equals,
            NetworkRegistry.ACCEPTVANILLA::equals
    );

    private static volatile BiConsumer<ServerPlayer, ExtRenderDistance> serverHandler = (player, payload) -> {
    };

    private static boolean registered = false;

    public ExtRenderDistance(FriendlyByteBuf buf) {
        this(buf.readVarInt());
    }

    public void write(FriendlyByteBuf buf) {
        buf.writeVarInt(this.renderDistance);
    }

    /**
     * Registers the message. Idempotent, so the client and server modules may both call it.
     */
    public static synchronized void init() {
        if (registered) return;
        registered = true;
        CHANNEL.messageBuilder(ExtRenderDistance.class, 0)
                .encoder(ExtRenderDistance::write)
                .decoder(ExtRenderDistance::new)
                .consumerMainThread((payload, ctxSupplier) -> {
                    NetworkEvent.Context ctx = ctxSupplier.get();
                    ServerPlayer sender = ctx.getSender();
                    if (sender != null) {
                        serverHandler.accept(sender, payload);
                    }
                    ctx.setPacketHandled(true);
                })
                .add();
    }

    /**
     * Installs the server-side handler. Set by the module that owns the extended-distance
     * behaviour rather than by c2me-base, which only owns the wire format.
     */
    public static void setServerHandler(BiConsumer<ServerPlayer, ExtRenderDistance> handler) {
        serverHandler = handler;
    }

    /** Client -> server. */
    public static void sendToServer(int renderDistance) {
        CHANNEL.send(PacketDistributor.SERVER.noArg(), new ExtRenderDistance(renderDistance));
    }
}
