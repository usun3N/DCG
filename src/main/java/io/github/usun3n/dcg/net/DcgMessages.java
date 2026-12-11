package io.github.usun3n.dcg.net;

import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

/**
 * All {@code dcg:main} play-phase messages (spec §7). Encoders/decoders only; handlers live in
 * {@link ServerNetHandler} and {@code client.ClientNetHandler}.
 */
public final class DcgMessages {
    private DcgMessages() {
    }

    // ---------------------------------------------------------------- handshake (§7.1)

    /** S→C right after login. */
    /**
     * {@code cacheKey}: what the client cache must be keyed with — DataVersion, the hash of the numeric
     * registry ids blobs depend on, and the server store's epoch (see {@code RegistryIdHash}).
     */
    public record Hello(int protocol, UUID worldId, int dataVersion, int streamDistanceCap, int trackDistance,
                        int features, byte[] bundleHash, long bundleSize, String cacheKey) {
        public static final int FEATURE_CACHE = 1;
        public static final int FEATURE_TASKS = 2;
        static final int MAX_CACHE_KEY = 256;

        public void encode(FriendlyByteBuf b) {
            b.writeVarInt(protocol);
            b.writeUUID(worldId);
            b.writeVarInt(dataVersion);
            b.writeVarInt(streamDistanceCap);
            b.writeVarInt(trackDistance);
            b.writeVarInt(features);
            b.writeByteArray(bundleHash);
            b.writeVarLong(bundleSize);
            b.writeUtf(cacheKey, MAX_CACHE_KEY);
        }

        public static Hello decode(FriendlyByteBuf b) {
            return new Hello(b.readVarInt(), b.readUUID(), b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(),
                    b.readByteArray(64), b.readVarLong(), b.readUtf(MAX_CACHE_KEY));
        }
    }

    /** C→S. {@code streamDistance} = min(server cap, client render distance). */
    public record HelloReply(int protocol, boolean cacheEnabled, int streamDistance, boolean workerEnabled,
                             int workerThreads, int workerMemoryMb) {
        public void encode(FriendlyByteBuf b) {
            b.writeVarInt(protocol);
            b.writeBoolean(cacheEnabled);
            b.writeVarInt(streamDistance);
            b.writeBoolean(workerEnabled);
            b.writeVarInt(workerThreads);
            b.writeVarInt(workerMemoryMb);
        }

        public static HelloReply decode(FriendlyByteBuf b) {
            return new HelloReply(b.readVarInt(), b.readBoolean(), b.readVarInt(), b.readBoolean(), b.readVarInt(), b.readVarInt());
        }
    }

    // ---------------------------------------------------------------- generation bundle (§7.2)

    /** C→S: send me the worldgen bundle. */
    public record BundleRequest(byte[] hash) {
        public void encode(FriendlyByteBuf b) {
            b.writeByteArray(hash);
        }

        public static BundleRequest decode(FriendlyByteBuf b) {
            return new BundleRequest(b.readByteArray(64));
        }
    }

    public record BundleChunk(int index, int total, byte[] data) {
        public void encode(FriendlyByteBuf b) {
            b.writeVarInt(index);
            b.writeVarInt(total);
            b.writeByteArray(data);
        }

        public static BundleChunk decode(FriendlyByteBuf b) {
            return new BundleChunk(b.readVarInt(), b.readVarInt(), b.readByteArray(DcgNetwork.MAX_CLIENTBOUND_PAYLOAD));
        }
    }

    /** C→S: the worker's fingerprint components (name → hex hash). */
    public record FingerprintReport(String[] names, String[] hashes) {
        public void encode(FriendlyByteBuf b) {
            b.writeVarInt(names.length);
            for (int i = 0; i < names.length; i++) {
                b.writeUtf(names[i], 256);
                b.writeUtf(hashes[i], 128);
            }
        }

        public static FingerprintReport decode(FriendlyByteBuf b) {
            int n = Math.min(b.readVarInt(), 4096);
            String[] names = new String[n];
            String[] hashes = new String[n];
            for (int i = 0; i < n; i++) {
                names[i] = b.readUtf(256);
                hashes[i] = b.readUtf(128);
            }
            return new FingerprintReport(names, hashes);
        }
    }

    /** S→C: whether this client's worker may take tasks. */
    public record FingerprintVerdict(boolean accepted, String detail) {
        public void encode(FriendlyByteBuf b) {
            b.writeBoolean(accepted);
            b.writeUtf(detail, 4096);
        }

        public static FingerprintVerdict decode(FriendlyByteBuf b) {
            return new FingerprintVerdict(b.readBoolean(), b.readUtf(4096));
        }
    }

    // ---------------------------------------------------------------- feature A (§7.3)

    /** S→C: chunks the client should show, with their revision. Also used for invalidation. */
    public record Manifest(ResourceLocation dimension, long[] positions, long[] revisions) {
        public static final int MAX_ENTRIES = 256;

        public void encode(FriendlyByteBuf b) {
            b.writeResourceLocation(dimension);
            b.writeVarInt(positions.length);
            for (int i = 0; i < positions.length; i++) {
                b.writeLong(positions[i]);
                b.writeVarLong(revisions[i]);
            }
        }

        public static Manifest decode(FriendlyByteBuf b) {
            ResourceLocation dim = b.readResourceLocation();
            int n = Math.min(b.readVarInt(), MAX_ENTRIES);
            long[] p = new long[n];
            long[] r = new long[n];
            for (int i = 0; i < n; i++) {
                p[i] = b.readLong();
                r[i] = b.readVarLong();
            }
            return new Manifest(dim, p, r);
        }
    }

    /** C→S: manifest entries the client does not have. */
    public record CacheReply(ResourceLocation dimension, long[] missing) {
        public void encode(FriendlyByteBuf b) {
            b.writeResourceLocation(dimension);
            b.writeLongArray(missing);
        }

        public static CacheReply decode(FriendlyByteBuf b) {
            return new CacheReply(b.readResourceLocation(), b.readLongArray(null, Manifest.MAX_ENTRIES));
        }
    }

    /** S→C: one stored (compressed) blob, exactly as in the server store. */
    public record Blob(ResourceLocation dimension, long pos, long revision, long digestHi, long digestLo, byte[] stored) {
        public void encode(FriendlyByteBuf b) {
            b.writeResourceLocation(dimension);
            b.writeLong(pos);
            b.writeVarLong(revision);
            b.writeLong(digestHi);
            b.writeLong(digestLo);
            b.writeByteArray(stored);
        }

        public static Blob decode(FriendlyByteBuf b) {
            return new Blob(b.readResourceLocation(), b.readLong(), b.readVarLong(), b.readLong(), b.readLong(),
                    b.readByteArray(DcgNetwork.MAX_CLIENTBOUND_PAYLOAD));
        }
    }

    // ---------------------------------------------------------------- tasks (§7.4)

    /**
     * C→S every 2 s.
     *
     * @param maxJobs     tasks the worker runs concurrently
     * @param benchB1     start-up benchmark: chunks/s to CARVERS with all threads (0 = not measured yet)
     * @param benchPregen start-up benchmark: decorated chunks/s for one pregen tile (0 = not measured yet)
     */
    public record WorkerStatus(boolean accepting, boolean idle, int running, int queued, float throughput, int fps,
                               int threads, int maxJobs, float benchB1, float benchPregen) {
        public void encode(FriendlyByteBuf b) {
            b.writeBoolean(accepting);
            b.writeBoolean(idle);
            b.writeVarInt(running);
            b.writeVarInt(queued);
            b.writeFloat(throughput);
            b.writeVarInt(fps);
            b.writeVarInt(threads);
            b.writeVarInt(maxJobs);
            b.writeFloat(benchB1);
            b.writeFloat(benchPregen);
        }

        public static WorkerStatus decode(FriendlyByteBuf b) {
            return new WorkerStatus(b.readBoolean(), b.readBoolean(), b.readVarInt(), b.readVarInt(), b.readFloat(),
                    b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readFloat(), b.readFloat());
        }
    }

    /**
     * S→C: a generation task. {@code inputs} is a {@link io.github.usun3n.dcg.task.ChunkBatch} (compressed);
     * if larger than one packet it arrives through {@link DownloadFragment}s with {@code downloadId}.
     */
    public record Assign(long taskId, long lease, ResourceLocation dimension, int kind, String targetStatus,
                         long[] outputs, long[] decorateOrder, long deadlineMs, boolean urgent, long downloadId,
                         byte[] inlineInputs) {
        public void encode(FriendlyByteBuf b) {
            b.writeLong(taskId);
            b.writeVarLong(lease);
            b.writeResourceLocation(dimension);
            b.writeVarInt(kind);
            b.writeUtf(targetStatus, 64);
            b.writeLongArray(outputs);
            b.writeLongArray(decorateOrder);
            b.writeVarLong(deadlineMs);
            b.writeBoolean(urgent);
            b.writeLong(downloadId);
            b.writeByteArray(inlineInputs);
        }

        public static Assign decode(FriendlyByteBuf b) {
            return new Assign(b.readLong(), b.readVarLong(), b.readResourceLocation(), b.readVarInt(), b.readUtf(64),
                    b.readLongArray(null, 4096), b.readLongArray(null, 4096), b.readVarLong(), b.readBoolean(),
                    b.readLong(), b.readByteArray(DcgNetwork.MAX_CLIENTBOUND_PAYLOAD));
        }
    }

    /** S→C: part of an oversized assignment input. */
    public record DownloadFragment(long downloadId, int index, int total, byte[] data) {
        public void encode(FriendlyByteBuf b) {
            b.writeLong(downloadId);
            b.writeVarInt(index);
            b.writeVarInt(total);
            b.writeByteArray(data);
        }

        public static DownloadFragment decode(FriendlyByteBuf b) {
            return new DownloadFragment(b.readLong(), b.readVarInt(), b.readVarInt(),
                    b.readByteArray(DcgNetwork.MAX_CLIENTBOUND_PAYLOAD));
        }
    }

    public record LeaseRevoke(long[] taskIds) {
        public void encode(FriendlyByteBuf b) {
            b.writeLongArray(taskIds);
        }

        public static LeaseRevoke decode(FriendlyByteBuf b) {
            return new LeaseRevoke(b.readLongArray(null, 4096));
        }
    }

    /** C→S: part of a result upload (≤ {@link DcgNetwork#UPLOAD_FRAGMENT_BYTES}). */
    public record UploadFragment(long uploadId, int index, int total, byte[] data) {
        public void encode(FriendlyByteBuf b) {
            b.writeLong(uploadId);
            b.writeVarInt(index);
            b.writeVarInt(total);
            b.writeByteArray(data);
        }

        public static UploadFragment decode(FriendlyByteBuf b) {
            return new UploadFragment(b.readLong(), b.readVarInt(), b.readVarInt(),
                    b.readByteArray(DcgNetwork.UPLOAD_FRAGMENT_BYTES));
        }
    }

    /** C→S: all fragments of {@code uploadId} were sent; they form the result of {@code taskId}. */
    public record UploadComplete(long uploadId, long taskId, long lease, long digestHi, long digestLo) {
        public void encode(FriendlyByteBuf b) {
            b.writeLong(uploadId);
            b.writeLong(taskId);
            b.writeVarLong(lease);
            b.writeLong(digestHi);
            b.writeLong(digestLo);
        }

        public static UploadComplete decode(FriendlyByteBuf b) {
            return new UploadComplete(b.readLong(), b.readLong(), b.readVarLong(), b.readLong(), b.readLong());
        }
    }

    public record TaskDecline(long taskId, long lease, int reason) {
        public static final int OVERLOADED = 0;
        public static final int LOW_FPS = 1;
        public static final int INTERNAL_ERROR = 2;
        public static final int WORKER_DOWN = 3;
        public static final int PREEMPTED = 4;

        public void encode(FriendlyByteBuf b) {
            b.writeLong(taskId);
            b.writeVarLong(lease);
            b.writeVarInt(reason);
        }

        public static TaskDecline decode(FriendlyByteBuf b) {
            return new TaskDecline(b.readLong(), b.readVarLong(), b.readVarInt());
        }
    }
}
