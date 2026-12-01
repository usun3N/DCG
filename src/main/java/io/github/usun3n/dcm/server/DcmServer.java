package io.github.usun3n.dcm.server;

import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.cache.BlobStreamer;
import io.github.usun3n.dcm.cache.ServerBlobService;
import io.github.usun3n.dcm.config.DcmServerConfig;
import io.github.usun3n.dcm.fingerprint.Fingerprint;
import io.github.usun3n.dcm.inject.Injector;
import io.github.usun3n.dcm.mixin.ChunkMapAccessor;
import io.github.usun3n.dcm.net.DcmMessages;
import io.github.usun3n.dcm.net.DcmNetwork;
import io.github.usun3n.dcm.task.GeneratedIndex;
import io.github.usun3n.dcm.task.TaskService;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * Everything DCM runs on the authoritative server, created per server instance.
 */
public final class DcmServer {
    private static volatile DcmServer instance;

    private final MinecraftServer server;
    private final UUID worldId;
    @Nullable
    private BlobStreamer streamer;
    private final GeneratedIndex generated;
    private final TaskService tasks;
    private final BundleService bundle;
    private final UploadAssembler uploads = new UploadAssembler();
    private Map<String, String> fingerprint = Map.of();
    private final List<LocalWorkerLink> harness = new ArrayList<>();

    private DcmServer(MinecraftServer server, UUID worldId) {
        this.server = server;
        this.worldId = worldId;
        Path dcmDir = server.getWorldPath(LevelResource.ROOT).resolve("dcm");
        this.generated = new GeneratedIndex(server);
        this.tasks = new TaskService(server, generated, new Injector(server), dcmDir);
        this.bundle = new BundleService(server);
    }

    @Nullable
    public static DcmServer get() {
        return instance;
    }

    /** ServerAboutToStart: configs are loaded, levels not yet created. */
    public static void start(MinecraftServer server) {
        ServerBlobService blobs = null;
        if (DcmServerConfig.CACHE_ENABLED.get()) {
            try {
                ServerBlobService.start(server);
                blobs = ServerBlobService.get();
            } catch (IOException e) {
                DcmMod.LOGGER.error("[DCM] could not open blob store; feature A disabled", e);
            }
        }
        UUID worldId;
        try {
            worldId = io.github.usun3n.dcm.cache.WorldIdentity.loadOrCreate(server.getWorldPath(LevelResource.ROOT).resolve("dcm"));
        } catch (IOException e) {
            DcmMod.LOGGER.error("[DCM] could not read world id", e);
            worldId = new UUID(0, 0);
        }
        DcmServer s = new DcmServer(server, worldId);
        if (blobs != null) {
            s.streamer = new BlobStreamer(server, blobs);
        }
        instance = s;
    }

    /** ServerStarted: levels exist. */
    public void onStarted() {
        bundle.build();
        long t0 = System.nanoTime();
        fingerprint = Fingerprint.compute(server, bundle.hashHex());
        DcmMod.LOGGER.info("[DCM] worldgen fingerprint {} ({} components, {} ms)", Fingerprint.overall(fingerprint),
                fingerprint.size(), (System.nanoTime() - t0) / 1_000_000);
    }

    public static void stop() {
        DcmServer s = instance;
        instance = null;
        if (s != null) {
            for (LocalWorkerLink l : s.harness) {
                l.detach();
            }
            s.tasks.shutdown();
        }
        ServerBlobService.stop();
    }

    public MinecraftServer server() {
        return server;
    }

    @Nullable
    public BlobStreamer streamer() {
        return streamer;
    }

    public TaskService tasks() {
        return tasks;
    }

    public BundleService bundle() {
        return bundle;
    }

    public GeneratedIndex generated() {
        return generated;
    }

    public UploadAssembler uploads() {
        return uploads;
    }

    public Map<String, String> fingerprint() {
        return fingerprint;
    }

    public List<String> relevantMods() {
        return new ArrayList<>(DcmServerConfig.WORLDGEN_MODS.get());
    }

    public void addHarness(LocalWorkerLink link) {
        harness.add(link);
    }

    // ------------------------------------------------------------------ events

    public void tick() {
        if (streamer != null) {
            streamer.tick();
        }
        tasks.tick();
        bundle.tick();
    }

    public void onHolderCreated(ServerLevel level, long pos) {
        tasks.onHolderCreated(level.dimension(), pos);
        generated.markPresent(level.dimension(), pos);
    }

    public void onPlayerJoin(ServerPlayer player) {
        if (!DcmNetwork.hasMod(player)) {
            return;
        }
        int features = 0;
        if (streamer != null) {
            features |= DcmMessages.Hello.FEATURE_CACHE;
        }
        if (DcmServerConfig.B1_ENABLED.get() && bundle.ready()) {
            features |= DcmMessages.Hello.FEATURE_TASKS;
        }
        int track = ((ChunkMapAccessor) player.serverLevel().getChunkSource().chunkMap).dcm$getViewDistance();
        int cap = streamer != null ? streamer.streamDistanceCap() : 0;
        DcmNetwork.send(player, new DcmMessages.Hello(DcmNetwork.PROTOCOL_INT, worldId,
                SharedConstants.getCurrentVersion().getDataVersion().getVersion(), cap, track, features,
                bundle.hash(), bundle.size()));
    }

    public void onPlayerLeave(ServerPlayer player) {
        if (streamer != null) {
            streamer.remove(player.getUUID());
        }
        tasks.removeWorker(player.getUUID());
        uploads.forget(player.getUUID());
    }
}
