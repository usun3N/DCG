package io.github.usun3n.dcg.client;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.cache.BlobCodec;
import io.github.usun3n.dcg.cache.BlobRegionFile;
import io.github.usun3n.dcg.cache.BlobStore;
import io.github.usun3n.dcg.cache.Digest128;
import io.github.usun3n.dcg.cache.ServerBlobService;
import io.github.usun3n.dcg.config.DcgClientConfig;
import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.net.DcgNetwork;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;

/**
 * Client side of feature A (spec §4.4, §4.5): the cache DB, manifest matching, blob application,
 * and dropping chunks that left the stream range.
 *
 * <p>Ordering against vanilla chunk packets: every vanilla chunk load bumps a per-position epoch.
 * A blob read is tagged with the epoch at the moment its message was handled (messages are handled
 * on the main thread in connection order); if vanilla delivered the chunk since, the blob is stale
 * and is not applied.
 */
public final class ClientCache {
    private static final int MAX_APPLIES_PER_TICK = 8;

    private record PendingApply(ResourceLocation dim, long pos, byte[] payload, int epoch, boolean fromHit) {
    }

    private final Minecraft mc = Minecraft.getInstance();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dcg-cache-io");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    private final BlobStore store;
    private final int streamDistance;
    private final int trackDistance;
    private final Long2IntOpenHashMap vanillaEpoch = new Long2IntOpenHashMap();
    private final LongOpenHashSet loaded = new LongOpenHashSet();
    private final ArrayDeque<PendingApply> pendingApplies = new ArrayDeque<>();
    private ResourceLocation currentDim;
    private boolean applyingBlob;
    private volatile boolean broken;
    private volatile boolean closed;
    private int tick;

    long hits;
    long fetched;
    long stale;

    private ClientCache(BlobStore store, int streamDistance, int trackDistance) {
        this.store = store;
        this.streamDistance = streamDistance;
        this.trackDistance = trackDistance;
    }

    /**
     * @param cacheKey the server's key ({@code Hello.cacheKey}): the cache is wiped when the server's
     *                 registry ids or blob store epoch changed, e.g. after a modpack update
     */
    public static ClientCache open(UUID worldId, String cacheKey, int streamDistance, int trackDistance) throws IOException {
        Path root = Minecraft.getInstance().gameDirectory.toPath().resolve("dcg-cache").resolve(worldId.toString());
        return new ClientCache(BlobStore.open(root, cacheKey), streamDistance, trackDistance);
    }

    public int streamDistance() {
        return streamDistance;
    }

    // ------------------------------------------------------------------ messages (main thread)

    public void onManifest(DcgMessages.Manifest m) {
        if (broken || closed) {
            return;
        }
        ClientLevel level = mc.level;
        if (level == null || !level.dimension().location().equals(m.dimension())) {
            return;
        }
        checkDimension(level);
        String dim = m.dimension().toString();
        int[] epochs = new int[m.positions().length];
        for (int i = 0; i < epochs.length; i++) {
            epochs[i] = vanillaEpoch.get(m.positions()[i]);
        }
        io.execute(() -> {
            if (closed || broken) {
                return;
            }
            List<PendingApply> hit = new ArrayList<>();
            LongArrayList missing = new LongArrayList();
            for (int i = 0; i < m.positions().length; i++) {
                long pos = m.positions()[i];
                try {
                    BlobRegionFile.Entry e = store.entry(dim, ChunkPos.getX(pos), ChunkPos.getZ(pos));
                    byte[] payload = e.present() && e.revision() == m.revisions()[i]
                            ? store.readPayload(dim, ChunkPos.getX(pos), ChunkPos.getZ(pos), ServerBlobService.MAX_BLOB_BYTES)
                            : null;
                    if (payload != null) {
                        hit.add(new PendingApply(m.dimension(), pos, payload, epochs[i], true));
                    } else {
                        missing.add(pos);
                    }
                } catch (IOException ex) {
                    missing.add(pos);
                }
            }
            mc.execute(() -> {
                if (closed || broken) {
                    return;
                }
                pendingApplies.addAll(hit);
                if (!missing.isEmpty()) {
                    DcgNetwork.sendToServer(new DcgMessages.CacheReply(m.dimension(), missing.toLongArray()));
                }
            });
        });
    }

    public void onBlob(DcgMessages.Blob m) {
        if (broken || closed) {
            return;
        }
        ClientLevel level = mc.level;
        if (level == null || !level.dimension().location().equals(m.dimension())) {
            return;
        }
        checkDimension(level);
        int epoch = vanillaEpoch.get(m.pos());
        String dim = m.dimension().toString();
        io.execute(() -> {
            if (closed || broken) {
                return;
            }
            byte[] payload;
            try {
                payload = BlobCodec.decompress(m.stored(), ServerBlobService.MAX_BLOB_BYTES);
                if (!Digest128.of(payload).equals(new Digest128(m.digestHi(), m.digestLo()))) {
                    DcgMod.LOGGER.warn("[DCG] blob digest mismatch for {}", new ChunkPos(m.pos()));
                    return;
                }
                store.putStored(dim, ChunkPos.getX(m.pos()), ChunkPos.getZ(m.pos()), m.revision(),
                        new Digest128(m.digestHi(), m.digestLo()), m.stored());
            } catch (IOException e) {
                DcgMod.LOGGER.warn("[DCG] bad blob for {}", new ChunkPos(m.pos()), e);
                return;
            }
            byte[] p = payload;
            mc.execute(() -> {
                if (closed || broken) {
                    return;
                }
                pendingApplies.add(new PendingApply(m.dimension(), m.pos(), p, epoch, false));
            });
        });
    }

    private void checkDimension(ClientLevel level) {
        ResourceLocation dim = level.dimension().location();
        if (!dim.equals(currentDim)) {
            currentDim = dim;
            loaded.clear();
            vanillaEpoch.clear();
            pendingApplies.clear();
        }
    }

    private boolean apply(ResourceLocation dimension, long pos, byte[] payload, int epochAtRequest) {
        ClientLevel level = mc.level;
        ClientPacketListener conn = mc.getConnection();
        if (level == null || conn == null || !level.dimension().location().equals(dimension)) {
            return false;
        }
        if (vanillaEpoch.get(pos) != epochAtRequest) {
            stale++;
            return false; // vanilla delivered fresher data in the meantime
        }
        ChunkPos center = mc.player == null ? null : mc.player.chunkPosition();
        if (center == null || !ChunkMap.isChunkInRange(ChunkPos.getX(pos), ChunkPos.getZ(pos), center.x, center.z, streamDistance + 1)) {
            return false;
        }
        if (broken) {
            return false;
        }
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(payload));
        ClientboundLevelChunkWithLightPacket packet;
        try {
            packet = new ClientboundLevelChunkWithLightPacket(buf);
        } catch (RuntimeException e) {
            disableOnError("decode blob packet", e);
            return false;
        }
        if (packet.getX() != ChunkPos.getX(pos) || packet.getZ() != ChunkPos.getZ(pos)) {
            DcgMod.LOGGER.warn("[DCG] blob for {} contains chunk {},{}", new ChunkPos(pos), packet.getX(), packet.getZ());
            return false;
        }
        applyingBlob = true;
        try {
            conn.handleLevelChunkWithLight(packet);
        } catch (RuntimeException e) {
            disableOnError("apply streamed chunk", e);
            return false;
        } finally {
            applyingBlob = false;
        }
        return true;
    }

    private void disableOnError(String stage, RuntimeException e) {
        if (broken) {
            return;
        }
        broken = true;
        ClientStreamState.reset();
        DcgMod.LOGGER.error("[DCG] client blob cache failed during {} — disabling cache and falling back to vanilla", stage, e);
    }

    // ------------------------------------------------------------------ chunk events (main thread)

    public void onChunkLoad(long pos) {
        loaded.add(pos);
        if (!applyingBlob) {
            vanillaEpoch.addTo(pos, 1);
        }
    }

    public void onChunkUnload(long pos) {
        loaded.remove(pos);
    }

    /** Main thread, every client tick. */
    public void tick() {
        if (broken || closed || mc.player == null || mc.getConnection() == null || mc.level == null) {
            return;
        }
        checkDimension(mc.level);
        for (int i = 0; i < MAX_APPLIES_PER_TICK && !pendingApplies.isEmpty() && !broken; i++) {
            PendingApply p = pendingApplies.pollFirst();
            if (apply(p.dim(), p.pos(), p.payload(), p.epoch())) {
                if (p.fromHit()) {
                    hits++;
                } else {
                    fetched++;
                }
            }
        }
        if (++tick % 20 != 0) {
            return;
        }
        ChunkPos c = mc.player.chunkPosition();
        // Never touch what vanilla tracks (it sends its own forget packets).
        int keep = Math.max(streamDistance, trackDistance) + 1;
        LongArrayList drop = new LongArrayList();
        for (long pos : loaded) {
            if (!ChunkMap.isChunkInRange(ChunkPos.getX(pos), ChunkPos.getZ(pos), c.x, c.z, keep)) {
                drop.add(pos);
            }
        }
        for (long pos : drop) {
            try {
                mc.getConnection().handleForgetLevelChunk(new ClientboundForgetLevelChunkPacket(ChunkPos.getX(pos), ChunkPos.getZ(pos)));
            } catch (RuntimeException e) {
                disableOnError("unload streamed chunk", e);
                return;
            }
            vanillaEpoch.remove(pos);
        }
        if (tick % (20 * 300) == 0) {
            long max = DcgClientConfig.CACHE_MAX_DISK_GB.get() * 1024L * 1024 * 1024;
            io.execute(() -> {
                try {
                    store.enforceDiskLimit(max);
                } catch (IOException e) {
                    DcgMod.LOGGER.warn("[DCG] cache eviction failed", e);
                }
            });
        }
    }

    public String statsLine() {
        if (broken) {
            return "cache: disabled (fallback after runtime error)";
        }
        return String.format("cache: hits=%d fetched=%d stale=%d loaded=%d", hits, fetched, stale, loaded.size());
    }

    public void close() {
        closed = true;
        pendingApplies.clear();
        io.execute(() -> {
            try {
                store.close();
            } catch (IOException e) {
                DcgMod.LOGGER.warn("[DCG] could not close cache", e);
            }
        });
        io.shutdown();
        try {
            if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
                io.shutdownNow();
            }
        } catch (InterruptedException e) {
            io.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    int trackDistance() {
        return trackDistance;
    }
}
