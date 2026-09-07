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

package com.ishland.c2me.server.utils.common;

import com.ishland.c2me.base.mixin.access.IServerChunkManager;
import com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import com.ishland.c2me.notickvd.common.ChunkLevelManagerExtension;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.ishland.c2me.base.common.compat.LoaderUtil;
import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.network.chat.Component;

public class C2MECommands {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("c2me")
                        .requires(source -> source.hasPermission(2))
                        .then(
                                Commands.literal("notick")
                                        .requires(unused -> com.ishland.c2me.notickvd.ModuleEntryPoint.enabled)
                                        .executes(C2MECommands::noTickCommand)
                        )
                        .then(
                                Commands.literal("pregen")
                                        .then(
                                                Commands.literal("stop")
                                                        .executes(C2MECommands::pregenStop)
                                        )
                                        .then(
                                                Commands.literal("status")
                                                        .executes(C2MECommands::pregenStatus)
                                        )
                                        .then(
                                                Commands.literal("index")
                                                        .executes(C2MECommands::pregenIndexStatus)
                                                        .then(
                                                                Commands.literal("clear")
                                                                        .executes(C2MECommands::pregenIndexClear)
                                                        )
                                        )
                                        .then(
                                                Commands.argument("centerX", IntegerArgumentType.integer())
                                                        .then(
                                                                Commands.argument("centerZ", IntegerArgumentType.integer())
                                                                        .then(
                                                                                Commands.argument("radius", IntegerArgumentType.integer(0))
                                                                                        .executes(ctx -> pregenStart(ctx, PregenCommand.DEFAULT_TILE, PregenCommand.DEFAULT_IN_FLIGHT))
                                                                                        .then(
                                                                                                Commands.argument("tile", IntegerArgumentType.integer(1, 64))
                                                                                                        .executes(ctx -> pregenStart(ctx, IntegerArgumentType.getInteger(ctx, "tile"), PregenCommand.DEFAULT_IN_FLIGHT))
                                                                                                        .then(
                                                                                                                Commands.argument("inFlight", IntegerArgumentType.integer(1, 4096))
                                                                                                                        .executes(ctx -> pregenStart(ctx, IntegerArgumentType.getInteger(ctx, "tile"), IntegerArgumentType.getInteger(ctx, "inFlight")))
                                                                                                        )
                                                                                        )
                                                                        )
                                                        )
                                        )
                        )
                        .then(
                                Commands.literal("debug")
                                        .requires(unused -> LoaderUtil.isDevelopmentEnvironment())
//                                        .then(
//                                                Commands.literal("mobcaps")
//                                                        .requires(unused -> com.ishland.c2me.notickvd.ModuleEntryPoint.enabled)
//                                                        .executes(C2MECommands::mobcapsCommand)
//                                        )
                        )
        );
    }

    /**
     * {@code /c2me pregen <centerX> <centerZ> <radius> [spacing] [inFlight]}.
     *
     * <p>Centre and radius are block coordinates, matching what other pregenerators take, so a
     * region generated by one can be compared against the same region generated by the other.
     */
    private static int pregenStart(CommandContext<CommandSourceStack> ctx, int tile, int inFlight) {
        final CommandSourceStack source = ctx.getSource();
        final int centerX = IntegerArgumentType.getInteger(ctx, "centerX");
        final int centerZ = IntegerArgumentType.getInteger(ctx, "centerZ");
        final int radius = IntegerArgumentType.getInteger(ctx, "radius");
        // A command source has no level until the server has finished loading its worlds, and the
        // console accepts typed commands before that point. Passing the null on produced two
        // NullPointerExceptions -- one here and one on the pregeneration thread, which reported
        // "Pregeneration failed" with a stack trace and no hint that the answer was simply to
        // wait. Say what is actually wrong instead.
        final ServerLevel level = source.getLevel();
        if (level == null) {
            source.sendFailure(Component.literal(
                    "No world is loaded yet: the server is still starting. Run this again once "
                            + "it has finished loading."));
            return 0;
        }
        // The source is only safe to touch from the server thread, and the pregenerator reports
        // from its own; hand it a sink that hops back.
        final MinecraftServer server = source.getServer();
        final boolean started = PregenCommand.start(level, centerX, centerZ, radius,
                tile, inFlight,
                message -> server.execute(() -> source.sendSuccess(() -> message, true)));
        if (!started) {
            source.sendFailure(Component.literal("A pregeneration is already running; /c2me pregen stop first"));
            return 0;
        }
        final PregenCommand.Task task = PregenCommand.current();
        final int total = task != null ? task.total() : 0;
        source.sendSuccess(() -> Component.literal(String.format(
                "Pregenerating %d chunks around (%d, %d), tile %d, %d in flight",
                total, centerX, centerZ, tile, inFlight)), true);
        return 1;
    }

    private static int pregenStop(CommandContext<CommandSourceStack> ctx) {
        if (!PregenCommand.stop()) {
            ctx.getSource().sendFailure(Component.literal("No pregeneration is running"));
            return 0;
        }
        ctx.getSource().sendSuccess(() -> Component.literal("Stopping pregeneration"), true);
        return 1;
    }

    private static int pregenStatus(CommandContext<CommandSourceStack> ctx) {
        final PregenCommand.Task task = PregenCommand.current();
        if (task == null) {
            ctx.getSource().sendSuccess(() -> Component.literal("No pregeneration is running"), false);
            return 0;
        }
        final String description = task.describe();
        ctx.getSource().sendSuccess(() -> Component.literal(description), false);
        return 1;
    }

    /** What the pregenerator already knows about this dimension, and where it is kept. */
    private static int pregenIndexStatus(CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final ServerLevel level = source.getLevel();
        if (level == null) {
            source.sendFailure(Component.literal("No world is loaded yet."));
            return 0;
        }
        final GeneratedChunkIndex index = PregenCommand.indexFor(level);
        final String description = String.format(
                "%d chunks generated across %d regions, in %s",
                index.markedChunks(), index.regionCount(), index.path());
        source.sendSuccess(() -> Component.literal(description), false);
        return 1;
    }

    private static int pregenIndexClear(CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final ServerLevel level = source.getLevel();
        if (level == null) {
            source.sendFailure(Component.literal("No world is loaded yet."));
            return 0;
        }
        // Refused rather than coordinated: a running pregeneration is writing into this index, and
        // clearing underneath it would have it re-save whatever it marked in the meantime, leaving
        // a half-cleared index that reflects neither state.
        if (PregenCommand.current() != null) {
            source.sendFailure(Component.literal(
                    "A pregeneration is running; /c2me pregen stop first"));
            return 0;
        }
        final GeneratedChunkIndex index = PregenCommand.indexFor(level);
        final long had = index.markedChunks();
        index.clear();
        source.sendSuccess(() -> Component.literal(String.format(
                "Cleared %d chunks from the pregeneration index; the next pregeneration will "
                        + "re-check everything", had)), true);
        return 1;
    }

    private static int noTickCommand(CommandContext<CommandSourceStack> ctx) {
        final ServerChunkCache chunkManager = ctx.getSource().getLevel().getChunkSource();
        final DistanceManager ticketManager = ((IServerChunkManager) chunkManager).getTicketManager();
        final long noTickPendingTicketUpdates = ((ChunkLevelManagerExtension) ticketManager).c2me$getPendingLoadsCount();
        ctx.getSource().sendSuccess(() -> Component.literal(String.format("No-tick chunk pending chunk loads: %d", noTickPendingTicketUpdates)), true);

        return 0;
    }

//    private static int mobcapsCommand(CommandContext<CommandSourceStack> ctx) {
//        final ServerWorld serverWorld = ctx.getSource().getLevel();
//        final ServerChunkCache chunkManager = serverWorld.getChunkSource();
//        final DistanceManager ticketManager = ((IServerChunkManager) chunkManager).getTicketManager();
//        final LongSet noTickOnlyChunks = ((ChunkLevelManagerExtension) ticketManager).getNoTickOnlyChunks();
//        final Iterable<Entity> iterable;
//        if (noTickOnlyChunks == null) {
//            iterable = serverWorld.iterateEntities();
//        } else {
//            iterable = new FilteringIterable<>(serverWorld.iterateEntities(), entity -> !noTickOnlyChunks.contains(entity.getChunkPos().toLong()));
//        }
//
//        ctx.getSource().sendSuccess(Component.literal("Mobcap details"), true);
//        for (Entity entity : iterable) {
//            if (entity instanceof MobEntity mobEntity) {
//                ctx.getSource().sendSuccess(Component.literal(String.format("%s: ", mobEntity.getType().getSpawnGroup().asString())).(mobEntity.getDisplayName()).append(String.format(" in %s", mobEntity.getChunkPos())), true);
//            }
//        }
//        return 0;
//    }

}
