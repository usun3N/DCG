package io.github.usun3n.dcg.server;

import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.net.DcgNetwork;
import io.github.usun3n.dcg.task.Task;
import io.github.usun3n.dcg.task.WorkerLink;
import java.util.Arrays;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** A worker reached through a player's client (spec §7.4). */
public final class PlayerWorkerLink implements WorkerLink {
    private static final int INLINE_LIMIT = 900_000;

    private final MinecraftServer server;
    private final UUID player;
    private final String name;

    public PlayerWorkerLink(MinecraftServer server, ServerPlayer player) {
        this.server = server;
        this.player = player.getUUID();
        this.name = player.getGameProfile().getName();
    }

    @Override
    public UUID id() {
        return player;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean connected() {
        return server.getPlayerList().getPlayer(player) != null;
    }

    @Override
    public void assign(Task task, Task.Assignment a, byte[] inputs) {
        ServerPlayer p = server.getPlayerList().getPlayer(player);
        if (p == null) {
            return;
        }
        long deadline = Math.max(0, a.deadlineMs() - System.currentTimeMillis());
        if (inputs.length <= INLINE_LIMIT) {
            DcgNetwork.send(p, new DcgMessages.Assign(task.id(), a.lease(), task.dimension().location(), task.kind(),
                    task.targetStatus(), task.outputs(), task.decorateOrder(), deadline, task.urgent(), 0L, inputs));
            return;
        }
        long downloadId = task.id() ^ (a.lease() << 20);
        int chunk = DcgNetwork.DOWNLOAD_FRAGMENT_BYTES;
        int total = (inputs.length + chunk - 1) / chunk;
        for (int i = 0; i < total; i++) {
            DcgNetwork.send(p, new DcgMessages.DownloadFragment(downloadId, i, total,
                    Arrays.copyOfRange(inputs, i * chunk, Math.min(inputs.length, (i + 1) * chunk))));
        }
        DcgNetwork.send(p, new DcgMessages.Assign(task.id(), a.lease(), task.dimension().location(), task.kind(),
                task.targetStatus(), task.outputs(), task.decorateOrder(), deadline, task.urgent(), downloadId, new byte[0]));
    }

    @Override
    public void revoke(long[] taskIds) {
        ServerPlayer p = server.getPlayerList().getPlayer(player);
        if (p != null) {
            DcgNetwork.send(p, new DcgMessages.LeaseRevoke(taskIds));
        }
    }
}
