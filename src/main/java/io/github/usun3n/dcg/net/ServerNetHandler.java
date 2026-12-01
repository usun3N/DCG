package io.github.usun3n.dcg.net;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.config.DcgServerConfig;
import io.github.usun3n.dcg.fingerprint.Fingerprint;
import io.github.usun3n.dcg.net.DcgMessages.*;
import io.github.usun3n.dcg.server.DcgServer;
import io.github.usun3n.dcg.server.PlayerWorkerLink;
import io.github.usun3n.dcg.task.TaskService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/** Server side of the client → server messages. Server thread. */
public final class ServerNetHandler {
    private ServerNetHandler() {
    }

    public static void onHelloReply(HelloReply m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg == null || m.protocol() != DcgNetwork.PROTOCOL_INT) {
            return;
        }
        if (m.cacheEnabled() && dcg.streamer() != null && m.streamDistance() > 0) {
            int sd = Math.max(2, Math.min(m.streamDistance(), dcg.streamer().streamDistanceCap()));
            dcg.streamer().activate(player, sd);
        }
        if (m.workerEnabled() && DcgServerConfig.B1_ENABLED.get() && dcg.bundle().ready()) {
            dcg.tasks().addWorker(new PlayerWorkerLink(dcg.server(), player));
        }
    }

    public static void onBundleRequest(BundleRequest m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null && dcg.tasks().worker(player.getUUID()) != null) {
            dcg.bundle().request(player, m.hash());
        }
    }

    public static void onFingerprint(FingerprintReport m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg == null || dcg.tasks().worker(player.getUUID()) == null) {
            return;
        }
        Map<String, String> worker = new LinkedHashMap<>();
        for (int i = 0; i < m.names().length; i++) {
            worker.put(m.names()[i], m.hashes()[i]);
        }
        List<String> diff = Fingerprint.mismatches(dcg.fingerprint(), worker, dcg.relevantMods());
        boolean ok = diff.isEmpty();
        dcg.tasks().setVerdict(player.getUUID(), ok, ok ? "match" : "mismatch " + diff);
        DcgNetwork.send(player, new FingerprintVerdict(ok, ok ? "" : String.join(", ", diff)));
        if (!ok) {
            DcgMod.LOGGER.warn("[DCG] worker of {} has a different worldgen environment: {}",
                    player.getGameProfile().getName(), diff);
            if (DcgServerConfig.REQUIRE_FINGERPRINT_MATCH.get()) {
                player.connection.disconnect(Component.literal("DCG: worldgen environment differs from the server: "
                        + String.join(", ", diff)));
            }
        }
    }

    public static void onCacheReply(CacheReply m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null && dcg.streamer() != null) {
            dcg.streamer().onCacheReply(player, m);
        }
    }

    public static void onWorkerStatus(WorkerStatus m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null) {
            dcg.tasks().onStatus(player.getUUID(), m);
        }
    }

    public static void onUploadFragment(UploadFragment m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg == null || dcg.tasks().worker(player.getUUID()) == null) {
            return;
        }
        if (!dcg.uploads().fragment(player.getUUID(), m.uploadId(), m.index(), m.total(), m.data())) {
            DcgMod.LOGGER.debug("[DCG] dropped upload fragment from {}", player.getGameProfile().getName());
        }
    }

    public static void onUploadComplete(UploadComplete m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg == null) {
            return;
        }
        TaskService tasks = dcg.tasks();
        long max = 4096L * DcgServerConfig.MAX_UPLOAD_PER_CHUNK_KIB.get() * 1024L;
        byte[] payload = dcg.uploads().complete(player.getUUID(), m.uploadId(), max, m.digestHi(), m.digestLo());
        if (payload == null) {
            tasks.onDecline(player.getUUID(), m.taskId(), m.lease(), TaskDecline.INTERNAL_ERROR);
            return;
        }
        tasks.onResult(player.getUUID(), m.taskId(), m.lease(), payload);
    }

    public static void onTaskDecline(TaskDecline m, ServerPlayer player) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null) {
            dcg.tasks().onDecline(player.getUUID(), m.taskId(), m.lease(), m.reason());
        }
    }
}
