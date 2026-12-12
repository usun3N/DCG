package io.github.usun3n.dcg.cache;

import io.github.usun3n.dcg.DcgMod;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.SharedConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * Server side of feature A storage (spec §4.1, §4.2): turns every chunk save into a blob.
 *
 * <p>The packet is built on the main thread (it reads block entities and light), compression,
 * hashing and file I/O run on a single low-priority I/O thread. A changed digest bumps the
 * revision and is reported through {@link #pollChanges()} for {@code CacheInvalidate}.
 */
public final class ServerBlobService {
    /** Upper bound for one decoded blob (also used by the client). */
    public static final int MAX_BLOB_BYTES = 8 * 1024 * 1024;
    /** Bound in-flight blob saves so a burst cannot OOM a low-RAM server. */
    private static final int MAX_QUEUED_SAVES = 2048;

    public record BlobChange(String dimension, int x, int z, long revision) {
    }

    private static volatile ServerBlobService instance;

    private final UUID worldId;
    private final BlobStore store;
    private final String clientCacheKey;
    private final ExecutorService io;
    private final Queue<BlobChange> changes = new ConcurrentLinkedQueue<>();

    private final AtomicLong written = new AtomicLong();
    private final AtomicLong unchanged = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong rawBytes = new AtomicLong();
    private final AtomicInteger queued = new AtomicInteger();

    private ServerBlobService(UUID worldId, BlobStore store, String clientCacheKey) {
        this.worldId = worldId;
        this.store = store;
        this.clientCacheKey = clientCacheKey;
        this.io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dcg-blob-io");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
    }

    @Nullable
    public static ServerBlobService get() {
        return instance;
    }

    public static void start(MinecraftServer server) throws IOException {
        Path dcgDir = server.getWorldPath(LevelResource.ROOT).resolve("dcg");
        UUID worldId = WorldIdentity.loadOrCreate(dcgDir);
        int dataVersion = SharedConstants.getCurrentVersion().getDataVersion().getVersion();
        String key = RegistryIdHash.storeKey(dataVersion, RegistryIdHash.compute(server.registryAccess()));
        BlobStore store = BlobStore.open(dcgDir.resolve("blobs"), key);
        instance = new ServerBlobService(worldId, store, RegistryIdHash.clientKey(key, store.epoch()));
        DcgMod.LOGGER.info("[DCG] blob store ready (worldId={}, {}, epoch={})", worldId, key, store.epoch());
    }

    /** What clients key their cache with (spec §4.4): store key + epoch, sent in {@code Hello}. */
    public String clientCacheKey() {
        return clientCacheKey;
    }

    public static void stop() {
        ServerBlobService s = instance;
        instance = null;
        if (s == null) {
            return;
        }
        s.io.shutdown();
        try {
            if (!s.io.awaitTermination(60, TimeUnit.SECONDS)) {
                DcgMod.LOGGER.warn("[DCG] blob I/O did not finish in 60s; {} saves dropped", s.queued.get());
                s.io.shutdownNow();
            }
        } catch (InterruptedException e) {
            s.io.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            try {
                s.store.close();
            } catch (IOException e) {
                DcgMod.LOGGER.error("[DCG] failed to close blob store", e);
            }
        }
    }

    public UUID worldId() {
        return worldId;
    }

    public BlobStore store() {
        return store;
    }

    /** Must be called on the server thread, from the chunk save path. */
    public void onChunkSaved(ServerLevel level, ChunkAccess chunk) {
        LevelChunk full = unwrap(chunk);
        if (full == null) {
            return; // proto chunks are never streamed (spec §4.2)
        }
        if (queued.get() >= MAX_QUEUED_SAVES) {
            return; // backpressure: streamer will recapture on demand if needed
        }
        byte[] payload;
        try {
            payload = encode(level, full);
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            DcgMod.LOGGER.warn("[DCG] could not encode blob for {} {}", level.dimension().location(), full.getPos(), e);
            return;
        }
        String dimension = level.dimension().location().toString();
        int x = full.getPos().x;
        int z = full.getPos().z;
        queued.incrementAndGet();
        io.execute(() -> {
            try {
                BlobRegionFile.PutResult r = store.put(dimension, x, z, payload);
                rawBytes.addAndGet(payload.length);
                if (r.changed()) {
                    written.incrementAndGet();
                    changes.add(new BlobChange(dimension, x, z, r.revision()));
                } else {
                    unchanged.incrementAndGet();
                }
            } catch (IOException | RuntimeException e) {
                failed.incrementAndGet();
                DcgMod.LOGGER.warn("[DCG] failed to store blob {} {},{}", dimension, x, z, e);
            } finally {
                queued.decrementAndGet();
            }
        });
    }

    /** Build a blob from a chunk that is loaded right now, without waiting for a save. */
    public void captureLoaded(ServerLevel level, LevelChunk chunk) {
        onChunkSaved(level, chunk);
    }

    /** Run on the blob I/O thread (keeps store reads ordered after pending writes). */
    public void submit(Runnable task) {
        io.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                DcgMod.LOGGER.warn("[DCG] blob I/O task failed", e);
            }
        });
    }

    /** Revisions that changed since the last poll. Drained by the streamer on the server thread. */
    @Nullable
    public BlobChange pollChanges() {
        return changes.poll();
    }

    public String statsLine() {
        return String.format("blobs: written=%d unchanged=%d failed=%d queued=%d avgRaw=%dB",
                written.get(), unchanged.get(), failed.get(), queued.get(),
                written.get() + unchanged.get() == 0 ? 0 : rawBytes.get() / (written.get() + unchanged.get()));
    }

    @Nullable
    private static LevelChunk unwrap(ChunkAccess chunk) {
        if (chunk instanceof LevelChunk lc) {
            return lc;
        }
        if (chunk instanceof ImposterProtoChunk imposter) {
            return imposter.getWrapped();
        }
        return null;
    }

    /** The blob payload is the vanilla chunk packet body (spec §4.2). */
    static byte[] encode(ServerLevel level, LevelChunk chunk) {
        ClientboundLevelChunkWithLightPacket packet =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(16 * 1024));
        try {
            packet.write(buf);
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }
}
