package io.github.usun3n.dcm.net;

import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.config.DcmServerConfig;
import io.github.usun3n.dcm.fingerprint.Fingerprint;
import io.github.usun3n.dcm.net.DcmMessages.*;
import io.github.usun3n.dcm.server.DcmServer;
import io.github.usun3n.dcm.server.PlayerWorkerLink;
import io.github.usun3n.dcm.task.TaskService;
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
        DcmServer dcm = DcmServer.get();
        if (dcm == null || m.protocol() != DcmNetwork.PROTOCOL_INT) {
            return;
        }
        if (m.cacheEnabled() && dcm.streamer() != null && m.streamDistance() > 0) {
            int sd = Math.max(2, Math.min(m.streamDistance(), dcm.streamer().streamDistanceCap()));
            dcm.streamer().activate(player, sd);
        }
        if (m.workerEnabled() && DcmServerConfig.B1_ENABLED.get() && dcm.bundle().ready()) {
            dcm.tasks().addWorker(new PlayerWorkerLink(dcm.server(), player));
        }
    }

    public static void onBundleRequest(BundleRequest m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null && dcm.tasks().worker(player.getUUID()) != null) {
            dcm.bundle().request(player, m.hash());
        }
    }

    public static void onFingerprint(FingerprintReport m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null || dcm.tasks().worker(player.getUUID()) == null) {
            return;
        }
        Map<String, String> worker = new LinkedHashMap<>();
        for (int i = 0; i < m.names().length; i++) {
            worker.put(m.names()[i], m.hashes()[i]);
        }
        List<String> diff = Fingerprint.mismatches(dcm.fingerprint(), worker, dcm.relevantMods());
        boolean ok = diff.isEmpty();
        dcm.tasks().setVerdict(player.getUUID(), ok, ok ? "match" : "mismatch " + diff);
        DcmNetwork.send(player, new FingerprintVerdict(ok, ok ? "" : String.join(", ", diff)));
        if (!ok) {
            DcmMod.LOGGER.warn("[DCM] worker of {} has a different worldgen environment: {}",
                    player.getGameProfile().getName(), diff);
            if (DcmServerConfig.REQUIRE_FINGERPRINT_MATCH.get()) {
                player.connection.disconnect(Component.literal("DCM: worldgen environment differs from the server: "
                        + String.join(", ", diff)));
            }
        }
    }

    public static void onCacheReply(CacheReply m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null && dcm.streamer() != null) {
            dcm.streamer().onCacheReply(player, m);
        }
    }

    public static void onWorkerStatus(WorkerStatus m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null) {
            dcm.tasks().onStatus(player.getUUID(), m);
        }
    }

    public static void onUploadFragment(UploadFragment m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null || dcm.tasks().worker(player.getUUID()) == null) {
            return;
        }
        if (!dcm.uploads().fragment(player.getUUID(), m.uploadId(), m.index(), m.total(), m.data())) {
            DcmMod.LOGGER.debug("[DCM] dropped upload fragment from {}", player.getGameProfile().getName());
        }
    }

    public static void onUploadComplete(UploadComplete m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm == null) {
            return;
        }
        TaskService tasks = dcm.tasks();
        long max = 4096L * DcmServerConfig.MAX_UPLOAD_PER_CHUNK_KIB.get() * 1024L;
        byte[] payload = dcm.uploads().complete(player.getUUID(), m.uploadId(), max, m.digestHi(), m.digestLo());
        if (payload == null) {
            tasks.onDecline(player.getUUID(), m.taskId(), m.lease(), TaskDecline.INTERNAL_ERROR);
            return;
        }
        tasks.onResult(player.getUUID(), m.taskId(), m.lease(), payload);
    }

    public static void onTaskDecline(TaskDecline m, ServerPlayer player) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null) {
            dcm.tasks().onDecline(player.getUUID(), m.taskId(), m.lease(), m.reason());
        }
    }
}
