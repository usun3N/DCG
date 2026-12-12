package io.github.usun3n.dcg.task;

import io.github.usun3n.dcg.cache.Digest128;
import io.github.usun3n.dcg.schedule.ChunkRect;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * One generation task (spec §3.4): a set of output chunks, a lock range, the server state of the
 * outputs at issue time, and the leases handed out for it.
 */
public final class Task {
    public static final int KIND_B1 = 0;
    public static final int KIND_PREGEN = 1;

    public enum State { PREPARING, READY, ASSIGNED, COMMITTING, DONE, ABANDONED }

    public record Assignment(UUID worker, long lease, long issuedMs, long deadlineMs) {
    }

    final long id;
    final int kind;
    final ResourceKey<Level> dimension;
    final ChunkRect lock;
    final long tileKey;
    final boolean urgent;
    final long createdMs;
    long[] outputs;
    long[] decorateOrder = new long[0];
    String targetStatus;
    /** pos → server tag at issue time (null value = absent). */
    final Map<Long, CompoundTag> inputs = new HashMap<>();
    /** B1 chunks claimed by a ChunkHolder before commit; skipped during partial injection. */
    final Set<Long> revokedChunks = new HashSet<>();
    byte[] inputBatch;
    State state = State.PREPARING;
    final List<Assignment> assignments = new ArrayList<>();
    /** Results currently being decoded/validated off the server thread. */
    int validating;
    int expirations;
    int rejections;
    double eta;
    /** Commit only when this many matching results arrived. */
    int requiredResults = 1;
    /** Valid results received (a worker may contribute twice in the determinism test). */
    int results;
    final Map<UUID, Map<Long, Digest128>> digests = new HashMap<>();
    @Nullable
    List<ChunkBatch.Entry> firstResult;
    @Nullable
    UUID firstResultWorker;

    Task(long id, int kind, ResourceKey<Level> dimension, ChunkRect lock, long tileKey, boolean urgent) {
        this.id = id;
        this.kind = kind;
        this.dimension = dimension;
        this.lock = lock;
        this.tileKey = tileKey;
        this.urgent = urgent;
        this.createdMs = System.currentTimeMillis();
    }

    public long id() {
        return id;
    }

    public int kind() {
        return kind;
    }

    public ResourceKey<Level> dimension() {
        return dimension;
    }

    public long[] outputs() {
        return outputs;
    }

    public long[] decorateOrder() {
        return decorateOrder;
    }

    public String targetStatus() {
        return targetStatus;
    }

    public boolean urgent() {
        return urgent;
    }

    @Nullable
    Assignment assignment(UUID worker, long lease) {
        for (Assignment a : assignments) {
            if (a.worker().equals(worker) && a.lease() == lease) {
                return a;
            }
        }
        return null;
    }

    boolean assignedTo(UUID worker) {
        for (Assignment a : assignments) {
            if (a.worker().equals(worker)) {
                return true;
            }
        }
        return false;
    }
}
