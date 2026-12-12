package io.github.usun3n.dcg.cache;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.config.DcgServerConfig;
import io.github.usun3n.dcg.mixin.ChunkMapAccessor;
import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.net.DcgNetwork;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;

/**
 * Feature A delivery (spec §4.3, §4.5): for every player with the mod, serves the ring between the
 * server's tracking range ("simulation distance + 1") and the stream distance from blobs.
 *
 * <p>Threading: selection and tickets on the server thread; blob index lookups, reads and sends on
 * the blob I/O thread (so reads are ordered after pending writes).
 */
public final class BlobStreamer {
    /** Loads a chunk that has no blob yet so a blob can be built (expires by itself). */
    public static final TicketType<ChunkPos> STREAM_TICKET =
            TicketType.create("dcg_stream", Comparator.comparingLong(ChunkPos::toLong), 300);

    /** Client has live data from vanilla tracking; resend only on a newer revision. */
    static final long KNOWN_LIVE = Long.MAX_VALUE;
    /** Needs a manifest entry. */
    static final long KNOWN_PENDING = -1L;

    private static final int PASS_INTERVAL_TICKS = 5;
    private static final int MAX_CANDIDATES_PER_PASS = 1024;
    private static final int MAX_TICKETS_PER_SESSION = 8;
    private static final int MAX_CAPTURES_PER_PASS = 16;
    private static final int CAPTURE_COOLDOWN_TICKS = 100;
    private static final int TICKET_LIFETIME = 300;

    private final MinecraftServer server;
    private final ServerBlobService blobs;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private int tick;

    final AtomicLong manifestEntries = new AtomicLong();
    final AtomicLong blobsSent = new AtomicLong();
    final AtomicLong bytesSent = new AtomicLong();

    public BlobStreamer(MinecraftServer server, ServerBlobService blobs) {
        this.server = server;
        this.blobs = blobs;
    }

    static final class Session {
        final UUID player;
        volatile ResourceKey<Level> dimension;
        volatile int dimEpoch;
        volatile int streamDistance;
        final ConcurrentHashMap<Long, Long> known = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<Long> requested = new ConcurrentLinkedQueue<>();
        final AtomicBoolean passInFlight = new AtomicBoolean();
        final AtomicBoolean sendInFlight = new AtomicBoolean();
        final Long2IntOpenHashMap tickets = new Long2IntOpenHashMap();
        final Long2IntOpenHashMap captureCooldown = new Long2IntOpenHashMap();
        long allowance;

        Session(UUID player, ResourceKey<Level> dimension, int streamDistance) {
            this.player = player;
            this.dimension = dimension;
            this.streamDistance = streamDistance;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** Called when the client confirmed it wants streaming. */
    public void activate(ServerPlayer player, int streamDistance) {
        Session s = new Session(player.getUUID(), player.level().dimension(), streamDistance);
        sessions.put(player.getUUID(), s);
        DcgMod.LOGGER.debug("[DCG] streaming {} chunks to {}", streamDistance, player.getGameProfile().getName());
    }

    public void remove(UUID player) {
        sessions.remove(player);
    }

    public boolean isStreaming(ServerPlayer player) {
        return sessions.containsKey(player.getUUID());
    }

    /** Maximum stream distance for this server: never beyond what clients are told to render. */
    public int streamDistanceCap() {
        return Math.max(2, Math.min(DcgServerConfig.CACHE_STREAM_DISTANCE.get(), server.getPlayerList().getViewDistance()));
    }

    // ------------------------------------------------------------------ vanilla hooks

    /**
     * From the ChunkMap mixin when vanilla stops tracking a chunk for a player. Returns true to
     * suppress the forget packet because the chunk stays visible through streaming (spec §4.3).
     */
    public boolean onVanillaUntrack(ServerPlayer player, ChunkPos pos) {
        Session s = sessions.get(player.getUUID());
        if (s == null || !player.isAlive() || player.level().dimension() != s.dimension) {
            return false;
        }
        ChunkPos center = player.chunkPosition();
        if (!ChunkMap.isChunkInRange(pos.x, pos.z, center.x, center.z, s.streamDistance)) {
            return false;
        }
        s.known.put(pos.toLong(), KNOWN_LIVE);
        return true;
    }

    // ------------------------------------------------------------------ client messages

    public void onCacheReply(ServerPlayer player, DcgMessages.CacheReply reply) {
        Session s = sessions.get(player.getUUID());
        if (s == null || !s.dimension.location().equals(reply.dimension())) {
            return;
        }
        for (long pos : reply.missing()) {
            if (s.known.containsKey(pos)) {
                s.requested.add(pos);
            }
        }
    }

    // ------------------------------------------------------------------ tick

    public void tick() {
        tick++;
        drainChanges();
        int bytesPerTick = DcgServerConfig.CACHE_STREAM_BYTES_PER_SEC.get() / 20;
        for (Session s : sessions.values()) {
            ServerPlayer player = server.getPlayerList().getPlayer(s.player);
            if (player == null) {
                sessions.remove(s.player);
                continue;
            }
            if (player.level().dimension() != s.dimension) {
                s.dimension = player.level().dimension();
                s.dimEpoch++;
                s.known.clear();
                s.requested.clear();
                s.tickets.clear();
                s.captureCooldown.clear();
            }
            // Cap burst to <= 256 KiB (~0.25s) so blob traffic does not head-of-line block sound/gameplay packets.
            long maxBurst = Math.min(256L * 1024, Math.max(bytesPerTick * 5L, 64L * 1024));
            s.allowance = Math.min(s.allowance + bytesPerTick, maxBurst);
            sendBlobs(s, player);
            if ((tick + (s.player.hashCode() & 0xFF)) % PASS_INTERVAL_TICKS == 0) {
                pass(s, player);
            }
        }
    }

    private void drainChanges() {
        ServerBlobService.BlobChange change;
        while ((change = blobs.pollChanges()) != null) {
            long pos = ChunkPos.asLong(change.x(), change.z());
            long revision = change.revision();
            for (Session s : sessions.values()) {
                if (s.dimension.location().toString().equals(change.dimension())) {
                    s.known.computeIfPresent(pos, (k, v) -> {
                        if (v == revision) {
                            return v;
                        }
                        // First save after leaving vanilla tracking: client already has this live state,
                        // so record the revision without triggering a redundant re-send.
                        if (v == KNOWN_LIVE) {
                            return revision;
                        }
                        return KNOWN_PENDING;
                    });
                }
            }
        }
    }

    private void pass(Session s, ServerPlayer player) {
        if (s.passInFlight.get()) {
            return;
        }
        ServerLevel level = player.serverLevel();
        int track = ((ChunkMapAccessor) level.getChunkSource().chunkMap).dcg$getViewDistance();
        int sd = s.streamDistance;
        int vx = player.getLastSectionPos().x();
        int vz = player.getLastSectionPos().z();
        ChunkPos center = player.chunkPosition();

        // Forget what is out of range (the client drops it itself) or owned by vanilla tracking.
        s.known.keySet().removeIf(p -> {
            int x = ChunkPos.getX(p);
            int z = ChunkPos.getZ(p);
            return !ChunkMap.isChunkInRange(x, z, center.x, center.z, sd + 1) || ChunkMap.isChunkInRange(x, z, vx, vz, track);
        });
        s.tickets.long2IntEntrySet().removeIf(e -> tick - e.getIntValue() > TICKET_LIFETIME);
        s.captureCooldown.long2IntEntrySet().removeIf(e -> tick - e.getIntValue() > CAPTURE_COOLDOWN_TICKS);

        float yaw = player.getYRot() * Mth.DEG_TO_RAD;
        double lookX = -Mth.sin(yaw);
        double lookZ = Mth.cos(yaw);
        List<long[]> candidates = new ArrayList<>();
        for (int dx = -sd; dx <= sd; dx++) {
            for (int dz = -sd; dz <= sd; dz++) {
                int x = center.x + dx;
                int z = center.z + dz;
                if (!ChunkMap.isChunkInRange(x, z, center.x, center.z, sd) || ChunkMap.isChunkInRange(x, z, vx, vz, track)) {
                    continue;
                }
                long pos = ChunkPos.asLong(x, z);
                Long known = s.known.get(pos);
                if (known != null && known != KNOWN_PENDING) {
                    continue;
                }
                double d2 = dx * dx + dz * dz;
                double cos = (dx * lookX + dz * lookZ) / Math.sqrt(Math.max(1.0, d2));
                long score = (long) (d2 * (1.25 - 0.5 * Math.max(0.0, cos)) * 16);
                candidates.add(new long[] {score, pos});
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        candidates.sort(Comparator.comparingLong(a -> a[0]));
        int n = Math.min(candidates.size(), MAX_CANDIDATES_PER_PASS);
        long[] positions = new long[n];
        for (int i = 0; i < n; i++) {
            positions[i] = candidates.get(i)[1];
        }

        String dim = s.dimension.location().toString();
        ResourceKey<Level> dimKey = s.dimension;
        s.passInFlight.set(true);
        blobs.submit(() -> {
            LongArrayList present = new LongArrayList();
            LongArrayList revisions = new LongArrayList();
            LongArrayList missing = new LongArrayList();
            try {
                for (long pos : positions) {
                    BlobRegionFile.Entry e = blobs.store().entry(dim, ChunkPos.getX(pos), ChunkPos.getZ(pos));
                    if (e.present()) {
                        present.add(pos);
                        revisions.add(e.revision());
                    } else {
                        missing.add(pos);
                    }
                }
            } catch (IOException e) {
                DcgMod.LOGGER.warn("[DCG] blob index lookup failed", e);
            }
            server.execute(() -> {
                s.passInFlight.set(false);
                applyPass(s, dimKey, present, revisions, missing);
            });
        });
    }

    private void applyPass(Session s, ResourceKey<Level> dim, LongArrayList present, LongArrayList revisions,
                           LongArrayList missing) {
        ServerPlayer player = server.getPlayerList().getPlayer(s.player);
        if (player == null || player.level().dimension() != dim || s.dimension != dim) {
            return;
        }
        // Manifest what exists.
        LongArrayList batchPos = new LongArrayList();
        LongArrayList batchRev = new LongArrayList();
        for (int i = 0; i < present.size(); i++) {
            long pos = present.getLong(i);
            Long cur = s.known.get(pos);
            if (cur != null && cur != KNOWN_PENDING) {
                continue;
            }
            s.known.put(pos, revisions.getLong(i));
            batchPos.add(pos);
            batchRev.add(revisions.getLong(i));
            if (batchPos.size() == DcgMessages.Manifest.MAX_ENTRIES) {
                sendManifest(player, dim, batchPos, batchRev);
            }
        }
        sendManifest(player, dim, batchPos, batchRev);

        // Build blobs for what does not exist yet: capture loaded chunks, load (or generate) the rest.
        ServerLevel level = player.serverLevel();
        int captured = 0;
        for (int i = 0; i < missing.size(); i++) {
            long pos = missing.getLong(i);
            int x = ChunkPos.getX(pos);
            int z = ChunkPos.getZ(pos);
            LevelChunk loaded = level.getChunkSource().getChunkNow(x, z);
            if (loaded != null) {
                if (captured < MAX_CAPTURES_PER_PASS
                        && (!s.captureCooldown.containsKey(pos) || tick - s.captureCooldown.get(pos) > CAPTURE_COOLDOWN_TICKS)) {
                    blobs.captureLoaded(level, loaded);
                    s.captureCooldown.put(pos, tick);
                    captured++;
                }
                continue;
            }
            if (s.tickets.containsKey(pos) || s.tickets.size() >= MAX_TICKETS_PER_SESSION) {
                continue;
            }
            // A worker is generating nearby (B1/P): adding a FULL ticket pulls neighbor ChunkHolders
            // up to the vanilla dependency radius (8 chunks) and would revoke that lease. Wait for injection.
            io.github.usun3n.dcg.server.DcgServer dcg = io.github.usun3n.dcg.server.DcgServer.get();
            if (dcg != null && dcg.tasks().isLockedNear(dim, x, z, 8)) {
                continue;
            }
            ChunkPos cp = new ChunkPos(x, z);
            level.getChunkSource().addRegionTicket(STREAM_TICKET, cp, 0, cp);
            s.tickets.put(pos, tick);
        }
    }

    private void sendManifest(ServerPlayer player, ResourceKey<Level> dim, LongArrayList pos, LongArrayList rev) {
        if (pos.isEmpty()) {
            return;
        }
        DcgNetwork.send(player, new DcgMessages.Manifest(dim.location(), pos.toLongArray(), rev.toLongArray()));
        manifestEntries.addAndGet(pos.size());
        pos.clear();
        rev.clear();
    }

    private void sendBlobs(Session s, ServerPlayer player) {
        if (s.requested.isEmpty() || s.allowance <= 0 || s.sendInFlight.get()) {
            return;
        }
        s.sendInFlight.set(true);
        long budget = s.allowance;
        int epoch = s.dimEpoch;
        String dim = s.dimension.location().toString();
        var dimLoc = s.dimension.location();
        blobs.submit(() -> {
            long sent = 0;
            try {
                Long pos;
                while (sent < budget && s.dimEpoch == epoch && (pos = s.requested.poll()) != null) {
                    if (!s.known.containsKey(pos)) {
                        continue;
                    }
                    int x = ChunkPos.getX(pos);
                    int z = ChunkPos.getZ(pos);
                    BlobRegionFile.Entry e = blobs.store().entry(dim, x, z);
                    byte[] stored = e.present() ? blobs.store().readStored(dim, x, z) : null;
                    if (s.dimEpoch != epoch) {
                        break;
                    }
                    if (stored == null) {
                        s.known.put(pos, KNOWN_PENDING);
                        continue;
                    }
                    if (stored.length > DcgNetwork.MAX_CLIENTBOUND_PAYLOAD - 4096) {
                        DcgMod.LOGGER.warn("[DCG] blob {} {},{} too large to stream ({} B)", dim, x, z, stored.length);
                        continue;
                    }
                    DcgNetwork.send(player, new DcgMessages.Blob(dimLoc, pos, e.revision(), e.digest().hi(), e.digest().lo(), stored));
                    if (s.dimEpoch == epoch) {
                        s.known.put(pos, e.revision());
                    }
                    sent += stored.length;
                    blobsSent.incrementAndGet();
                }
            } catch (IOException e) {
                DcgMod.LOGGER.warn("[DCG] blob read failed", e);
            }
            long spent = sent;
            bytesSent.addAndGet(spent);
            server.execute(() -> {
                s.allowance -= spent;
                s.sendInFlight.set(false);
            });
        });
    }

    @Nullable
    Session session(UUID player) {
        return sessions.get(player);
    }

    public String statsLine() {
        return String.format("stream: sessions=%d manifest=%d blobs=%d bytes=%dKiB",
                sessions.size(), manifestEntries.get(), blobsSent.get(), bytesSent.get() >> 10);
    }
}
