package io.github.usun3n.dcm.command;

import com.mojang.brigadier.CommandDispatcher;
import io.github.usun3n.dcm.DcmMode;
import io.github.usun3n.dcm.cache.ServerBlobService;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * {@code /dcm} admin commands (spec §7.5). M0: {@code /dcm stats} for baseline measurements (§10.1).
 */
public final class DcmCommands {
    private DcmCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("dcm")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("stats").executes(ctx -> stats(ctx.getSource()))));
    }

    private static int stats(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        double mspt = server.getAverageTickTime();
        long[] times = server.tickTimes;
        long worstNanos = 0;
        for (long t : times) {
            worstNanos = Math.max(worstNanos, t);
        }
        Runtime rt = Runtime.getRuntime();
        String header = String.format(
                "[DCM] mode=%s mspt=%.2f worst100=%.1fms heap=%dMB/%dMB",
                DcmMode.current(), mspt, worstNanos / 1_000_000.0,
                (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20);
        src.sendSuccess(() -> Component.literal(header), false);
        for (ServerLevel level : server.getAllLevels()) {
            int loaded = level.getChunkSource().getLoadedChunksCount();
            src.sendSuccess(() -> Component.literal(String.format("  %s loadedChunks=%d",
                    level.dimension().location(), loaded)), false);
        }
        ServerBlobService blobs = ServerBlobService.get();
        src.sendSuccess(() -> Component.literal("  " + (blobs == null ? "blobs: disabled" : blobs.statsLine())), false);
        return 1;
    }
}
