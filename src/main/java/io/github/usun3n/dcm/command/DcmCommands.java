package io.github.usun3n.dcm.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.github.usun3n.dcm.DcmMode;
import io.github.usun3n.dcm.cache.ServerBlobService;
import io.github.usun3n.dcm.finalize.FinalizeGate;
import io.github.usun3n.dcm.server.DcmServer;
import io.github.usun3n.dcm.server.LocalWorkerLink;
import io.github.usun3n.dcm.task.TaskService;
import java.util.function.Supplier;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * {@code /dcm} admin commands (spec §7.5).
 */
public final class DcmCommands {
    private DcmCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("dcm")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("stats").executes(ctx -> stats(ctx.getSource())))
                .then(Commands.literal("worker")
                        .then(Commands.literal("list").executes(ctx -> workerList(ctx.getSource())))
                        .then(Commands.literal("disable").then(Commands.argument("player", EntityArgument.player())
                                .executes(ctx -> workerDisable(ctx, true))))
                        .then(Commands.literal("enable").then(Commands.argument("player", EntityArgument.player())
                                .executes(ctx -> workerDisable(ctx, false)))))
                .then(Commands.literal("blob").then(Commands.literal("rebuild")
                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, 64))
                                .executes(ctx -> blobRebuild(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "radius"))))))
                .then(Commands.literal("pregen")
                        .then(Commands.literal("start").executes(ctx -> pregen(ctx.getSource(), false)))
                        .then(Commands.literal("pause").executes(ctx -> pregen(ctx.getSource(), true)))
                        .then(Commands.literal("reset").executes(ctx -> {
                            DcmServer dcm = DcmServer.get();
                            if (dcm == null) {
                                return 0;
                            }
                            dcm.tasks().resetPregen();
                            say(ctx.getSource(), "[DCM] " + dcm.tasks().pregenStatus());
                            return 1;
                        }))
                        .then(Commands.literal("status").executes(ctx -> pregenStatus(ctx.getSource()))))
                .then(Commands.literal("debug").then(Commands.literal("worker").then(Commands.literal("attach")
                        .then(Commands.argument("port", IntegerArgumentType.integer(1, 65535))
                                .then(Commands.argument("token", StringArgumentType.word())
                                        .executes(DcmCommands::attach)))))));
    }

    private static void say(CommandSourceStack src, String text) {
        src.sendSuccess(() -> Component.literal(text), false);
    }

    private static int stats(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        long worstNanos = 0;
        for (long t : server.tickTimes) {
            worstNanos = Math.max(worstNanos, t);
        }
        Runtime rt = Runtime.getRuntime();
        say(src, String.format("[DCM] mode=%s mspt=%.2f worst100=%.1fms heap=%dMB/%dMB",
                DcmMode.current(), server.getAverageTickTime(), worstNanos / 1_000_000.0,
                (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20));
        for (ServerLevel level : server.getAllLevels()) {
            int loaded = level.getChunkSource().getLoadedChunksCount();
            say(src, String.format("  %s loadedChunks=%d", level.dimension().location(), loaded));
        }
        ServerBlobService blobs = ServerBlobService.get();
        say(src, "  " + (blobs == null ? "blobs: disabled" : blobs.statsLine()));
        DcmServer dcm = DcmServer.get();
        if (dcm != null) {
            if (dcm.streamer() != null) {
                say(src, "  " + dcm.streamer().statsLine());
            }
            say(src, "  " + dcm.tasks().statsLine());
            say(src, "  " + dcm.tasks().pregenStatus());
        }
        say(src, "  " + FinalizeGate.statsLine());
        return 1;
    }

    private static int workerList(CommandSourceStack src) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null) {
            return 0;
        }
        var lines = dcm.tasks().workerLines();
        say(src, "[DCM] workers: " + lines.size());
        lines.forEach(l -> say(src, "  " + l));
        return lines.size();
    }

    private static int workerDisable(CommandContext<CommandSourceStack> ctx, boolean disabled) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer p = EntityArgument.getPlayer(ctx, "player");
        DcmServer dcm = DcmServer.get();
        boolean ok = dcm != null && dcm.tasks().setDisabled(p.getUUID(), disabled);
        say(ctx.getSource(), ok ? "[DCM] worker of " + p.getGameProfile().getName() + (disabled ? " disabled" : " enabled")
                : "[DCM] " + p.getGameProfile().getName() + " has no worker");
        return ok ? 1 : 0;
    }

    /** Build blobs for existing chunks around the caller (spec §4.2). Loads chunks synchronously, in batches. */
    private static int blobRebuild(CommandSourceStack src, int radius) {
        ServerBlobService blobs = ServerBlobService.get();
        DcmServer dcm = DcmServer.get();
        if (blobs == null || dcm == null) {
            say(src, "[DCM] feature A is disabled");
            return 0;
        }
        ServerLevel level = src.getLevel();
        int cx = (int) Math.floor(src.getPosition().x) >> 4;
        int cz = (int) Math.floor(src.getPosition().z) >> 4;
        int done = 0;
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                if (!dcm.generated().exists(level.dimension(), x, z)) {
                    continue;
                }
                var chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, true);
                if (chunk instanceof LevelChunk lc) {
                    blobs.captureLoaded(level, lc);
                    done++;
                }
            }
        }
        int n = done;
        say(src, "[DCM] queued " + n + " blobs");
        return n;
    }

    private static int pregen(CommandSourceStack src, boolean pause) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null) {
            return 0;
        }
        dcm.tasks().setPregenPaused(pause);
        dcm.tasks().saveState();
        say(src, "[DCM] " + dcm.tasks().pregenStatus());
        return 1;
    }

    private static int pregenStatus(CommandSourceStack src) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null) {
            return 0;
        }
        TaskService tasks = dcm.tasks();
        say(src, "[DCM] " + tasks.pregenStatus());
        return 1;
    }

    private static int attach(CommandContext<CommandSourceStack> ctx) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null) {
            return 0;
        }
        int port = IntegerArgumentType.getInteger(ctx, "port");
        String token = StringArgumentType.getString(ctx, "token");
        try {
            LocalWorkerLink link = LocalWorkerLink.attach(dcm, "127.0.0.1", port, token);
            dcm.addHarness(link);
            say(ctx.getSource(), "[DCM] attached harness worker " + link.name());
            return 1;
        } catch (java.io.IOException e) {
            Supplier<Component> msg = () -> Component.literal("[DCM] attach failed: " + e.getMessage());
            ctx.getSource().sendFailure(msg.get());
            return 0;
        }
    }
}
