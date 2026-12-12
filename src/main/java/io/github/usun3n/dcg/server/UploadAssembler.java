package io.github.usun3n.dcg.server;

import io.github.usun3n.dcg.cache.Digest128;
import io.github.usun3n.dcg.net.DcgNetwork;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * Reassembles {@code UploadFragment}s (spec §7.4) with per-player limits (spec §9.1).
 * Server thread only.
 */
public final class UploadAssembler {
    static final int MAX_UPLOADS_PER_PLAYER = 16;
    static final long MAX_UPLOAD_BYTES = 64L * 1024 * 1024;
    static final long MAX_BYTES_PER_SECOND = 16L * 1024 * 1024;
    static final long UPLOAD_TTL_MS = 60_000;

    private static final class Upload {
        final byte[][] parts;
        int received;
        long bytes;
        long lastActivityMs;

        Upload(int total, long now) {
            parts = new byte[total][];
            lastActivityMs = now;
        }
    }

    private static final class PlayerState {
        final Map<Long, Upload> uploads = new HashMap<>();
        long windowStart;
        long windowBytes;
    }

    private final Map<UUID, PlayerState> players = new HashMap<>();

    /** @return false if the fragment violates a limit (caller may count a violation) */
    public boolean fragment(UUID player, long uploadId, int index, int total, byte[] data) {
        if (total <= 0 || index < 0 || index >= total || (long) total * DcgNetwork.UPLOAD_FRAGMENT_BYTES > MAX_UPLOAD_BYTES) {
            return false;
        }
        PlayerState ps = players.computeIfAbsent(player, k -> new PlayerState());
        long now = System.currentTimeMillis();
        if (now - ps.windowStart > 1000) {
            ps.windowStart = now;
            ps.windowBytes = 0;
        }
        ps.windowBytes += data.length;
        if (ps.windowBytes > MAX_BYTES_PER_SECOND) {
            ps.uploads.remove(uploadId);
            return false;
        }
        Upload u = ps.uploads.get(uploadId);
        if (u == null) {
            if (ps.uploads.size() >= MAX_UPLOADS_PER_PLAYER) {
                ps.uploads.values().removeIf(up -> now - up.lastActivityMs > UPLOAD_TTL_MS);
                if (ps.uploads.size() >= MAX_UPLOADS_PER_PLAYER) {
                    return false;
                }
            }
            u = new Upload(total, now);
            ps.uploads.put(uploadId, u);
        }
        if (u.parts.length != total || u.parts[index] != null || u.bytes + data.length > MAX_UPLOAD_BYTES) {
            ps.uploads.remove(uploadId);
            return false;
        }
        u.parts[index] = data;
        u.received++;
        u.bytes += data.length;
        u.lastActivityMs = now;
        return true;
    }

    /**
     * Complete an upload: all fragments present and the digest matches.
     * Returns the payload or null (and drops the upload).
     */
    @Nullable
    public byte[] complete(UUID player, long uploadId, long maxBytes, long digestHi, long digestLo) {
        PlayerState ps = players.get(player);
        Upload u = ps == null ? null : ps.uploads.remove(uploadId);
        if (u == null || u.received != u.parts.length || u.bytes > maxBytes || u.bytes > MAX_UPLOAD_BYTES) {
            return null;
        }
        byte[] all = new byte[(int) u.bytes];
        int offset = 0;
        for (int i = 0; i < u.parts.length; i++) {
            byte[] p = u.parts[i];
            System.arraycopy(p, 0, all, offset, p.length);
            offset += p.length;
            u.parts[i] = null;
        }
        Digest128 d = Digest128.of(all);
        return d.hi() == digestHi && d.lo() == digestLo ? all : null;
    }

    public void forget(UUID player) {
        players.remove(player);
    }
}
