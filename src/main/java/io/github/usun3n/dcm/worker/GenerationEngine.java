package io.github.usun3n.dcm.worker;

import com.mojang.datafixers.util.Either;
import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.mixin.ChunkMapAccessor;
import io.github.usun3n.dcm.mixin.ServerChunkCacheInvoker;
import io.github.usun3n.dcm.task.ChunkBatch;
import io.github.usun3n.dcm.worker.ipc.IpcProtocol;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;

/**
 * Runs generation tasks inside the worker's real ServerLevel (spec §3.3, §5.3, §6A.2).
 *
 * <p>Per task: (1) wait until none of the output chunks is held in memory, (2) write the server's
 * state of every output into this world (absent → delete), (3) request the target status with a
 * ticket — all at once for B1, one interior chunk after another in a fixed order for pregen so
 * overlapping decorations are deterministic, (4) serialize every output with the vanilla serializer,
 * (5) drop the tickets. Server thread only (driven by the server tick).
 */
public final class GenerationEngine {
    static final TicketType<ChunkPos> WORKER_TICKET = TicketType.create("dcm_worker", Comparator.comparingLong(ChunkPos::toLong));
    private static final int MAX_WAIT_TICKS = 1200;

    private final MinecraftServer server;
    private final ConcurrentLinkedQueue<IpcProtocol.Task> incoming = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> cancels = new ConcurrentLinkedQueue<>();
    private final List<Job> jobs = new ArrayList<>();
    private final Consumer<IpcProtocol.Result> results;
    private final int maxConcurrent;

    private volatile int running;
    private volatile int queued;
    private double chunksPerSec;

    private enum Stage { PREPARE, GENERATE, COLLECT }

    private final class Job {
        final IpcProtocol.Task task;
        final ServerLevel level;
        final long startNanos = System.nanoTime();
        Map<Long, CompoundTag> inputs;
        Stage stage = Stage.PREPARE;
        int waitTicks;
        int orderIndex;
        final List<CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>> pending = new ArrayList<>();
        final Set<Long> ticketed = new HashSet<>();
        final int ticketLevel;
        final ChunkStatus target;

        Job(IpcProtocol.Task task, ServerLevel level, ChunkStatus target) {
            this.task = task;
            this.level = level;
            this.target = target;
            this.ticketLevel = ChunkLevel.byStatus(target);
        }
    }

    public GenerationEngine(MinecraftServer server, int maxConcurrent, Consumer<IpcProtocol.Result> results) {
        this.server = server;
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.results = results;
    }

    public void submit(IpcProtocol.Task task) {
        incoming.add(task);
        queued = incoming.size();
    }

    public void cancel(long taskId) {
        cancels.add(taskId);
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public int running() {
        return running;
    }

    public int queued() {
        return queued;
    }

    public float throughput() {
        return (float) chunksPerSec;
    }

    /** Server thread, every tick. */
    public void tick() {
        Long cancel;
        while ((cancel = cancels.poll()) != null) {
            long id = cancel;
            incoming.removeIf(t -> t.taskId() == id);
            for (Iterator<Job> it = jobs.iterator(); it.hasNext(); ) {
                Job j = it.next();
                if (j.task.taskId() == id) {
                    releaseTickets(j);
                    it.remove();
                }
            }
        }
        while (jobs.size() < maxConcurrent && !incoming.isEmpty()) {
            IpcProtocol.Task t = incoming.poll();
            Job j = start(t);
            if (j != null) {
                jobs.add(j);
            }
        }
        for (Iterator<Job> it = jobs.iterator(); it.hasNext(); ) {
            Job j = it.next();
            try {
                if (advance(j)) {
                    it.remove();
                }
            } catch (RuntimeException | IOException e) {
                DcmMod.LOGGER.error("[DCM] worker task {} failed", j.task.taskId(), e);
                releaseTickets(j);
                fail(j.task, e.toString());
                it.remove();
            }
        }
        running = jobs.size();
        queued = incoming.size();
    }

    private Job start(IpcProtocol.Task t) {
        ResourceLocation dimId = ResourceLocation.tryParse(t.dimension());
        ServerLevel level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        ChunkStatus target = ChunkStatus.byName(t.targetStatus());
        if (level == null || (target != ChunkStatus.CARVERS && target != ChunkStatus.FEATURES)) {
            fail(t, "bad task: " + t.dimension() + " " + t.targetStatus());
            return null;
        }
        Job j = new Job(t, level, target);
        try {
            j.inputs = new HashMap<>();
            for (ChunkBatch.Entry e : ChunkBatch.decode(t.inputs(), t.outputs().length * 4 * 1024 * 1024)) {
                j.inputs.put(e.pos(), e.data());
            }
        } catch (IOException e) {
            fail(t, "bad inputs: " + e);
            return null;
        }
        return j;
    }

    /** @return true when the job is finished (successfully or not) */
    private boolean advance(Job j) throws IOException {
        ChunkMap chunkMap = j.level.getChunkSource().chunkMap;
        ChunkMapAccessor acc = (ChunkMapAccessor) chunkMap;
        switch (j.stage) {
            case PREPARE -> {
                long[] halo = halo(j);
                for (long[] set : new long[][] {j.task.outputs(), halo}) {
                    for (long pos : set) {
                        if (acc.dcm$getVisibleChunkIfPresent(pos) != null || acc.dcm$getUpdatingChunkIfPresent(pos) != null
                                || acc.dcm$pendingUnloads().containsKey(pos)) {
                            if (++j.waitTicks > MAX_WAIT_TICKS) {
                                fail(j.task, "chunks stayed loaded in the worker");
                                return true;
                            }
                            return false;
                        }
                    }
                }
                for (long pos : j.task.outputs()) {
                    ChunkPos cp = new ChunkPos(pos);
                    chunkMap.write(cp, j.inputs.get(pos)); // null deletes: regenerate from scratch
                    acc.dcm$markPositionReplaceable(cp);
                }
                // Decorations read a little beyond the chunks they may write. Reset the ring just outside the
                // outputs to "never generated" so it is regenerated to its minimal status: the result then no
                // longer depends on what this worker happened to generate there earlier (spec §6A.2, §6A.5).
                for (long pos : halo) {
                    ChunkPos cp = new ChunkPos(pos);
                    chunkMap.write(cp, null);
                    acc.dcm$markPositionReplaceable(cp);
                }
                j.stage = Stage.GENERATE;
                if (j.task.decorateOrder().length == 0) {
                    for (long pos : j.task.outputs()) {
                        request(j, pos);
                    }
                } else {
                    request(j, j.task.decorateOrder()[0]);
                }
                return false;
            }
            case GENERATE -> {
                for (CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> f : j.pending) {
                    if (!f.isDone()) {
                        return false;
                    }
                    if (f.isCompletedExceptionally() || f.join().right().isPresent()) {
                        releaseTickets(j);
                        fail(j.task, "chunk generation failed");
                        return true;
                    }
                }
                j.pending.clear();
                if (j.task.decorateOrder().length > 0 && ++j.orderIndex < j.task.decorateOrder().length) {
                    request(j, j.task.decorateOrder()[j.orderIndex]);
                    return false;
                }
                j.stage = Stage.COLLECT;
                return false;
            }
            case COLLECT -> {
                List<ChunkBatch.Entry> out = new ArrayList<>(j.task.outputs().length);
                for (long pos : j.task.outputs()) {
                    ChunkHolder holder = acc.dcm$getUpdatingChunkIfPresent(pos);
                    if (holder == null) {
                        holder = acc.dcm$getVisibleChunkIfPresent(pos);
                    }
                    ChunkAccess chunk = holder == null ? null : holder.getLastAvailable();
                    if (chunk == null) {
                        releaseTickets(j);
                        fail(j.task, "output " + new ChunkPos(pos) + " not available");
                        return true;
                    }
                    out.add(new ChunkBatch.Entry(pos, ChunkSerializer.write(j.level, chunk)));
                }
                byte[] batch = ChunkBatch.encode(out);
                releaseTickets(j);
                long millis = (System.nanoTime() - j.startNanos) / 1_000_000;
                double rate = j.task.outputs().length / Math.max(0.001, millis / 1000.0);
                chunksPerSec = chunksPerSec == 0 ? rate : chunksPerSec * 0.8 + rate * 0.2;
                results.accept(new IpcProtocol.Result(j.task.taskId(), true, "", millis, batch));
                return true;
            }
        }
        return true;
    }

    /**
     * How far around the outputs the worker resets its own world before a pregen task. Decorations read
     * beyond what they write, and structure pieces keep placement state in their start chunk (e.g. a
     * mineshaft's "spawner placed" flag), which can be up to 8 chunks away (the structure reference range).
     */
    static final int HALO = Integer.getInteger("dcm.haloRadius", 8);

    /** Pregen only: chunks within {@link #HALO} of the output range but not in it. */
    private static long[] halo(Job j) {
        if (j.task.decorateOrder().length == 0) {
            return new long[0];
        }
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        Set<Long> outputs = new HashSet<>();
        for (long pos : j.task.outputs()) {
            outputs.add(pos);
            minX = Math.min(minX, ChunkPos.getX(pos));
            maxX = Math.max(maxX, ChunkPos.getX(pos));
            minZ = Math.min(minZ, ChunkPos.getZ(pos));
            maxZ = Math.max(maxZ, ChunkPos.getZ(pos));
        }
        List<Long> out = new ArrayList<>();
        for (int x = minX - HALO; x <= maxX + HALO; x++) {
            for (int z = minZ - HALO; z <= maxZ + HALO; z++) {
                long pos = ChunkPos.asLong(x, z);
                if (!outputs.contains(pos)) {
                    out.add(pos);
                }
            }
        }
        return out.stream().mapToLong(Long::longValue).toArray();
    }

    private void request(Job j, long pos) {
        ChunkPos cp = new ChunkPos(pos);
        j.level.getChunkSource().chunkMap.getDistanceManager().addTicket(WORKER_TICKET, cp, j.ticketLevel, cp);
        j.ticketed.add(pos);
        j.pending.add(((ServerChunkCacheInvoker) j.level.getChunkSource())
                .dcm$getChunkFutureMainThread(cp.x, cp.z, j.target, true));
    }

    private void releaseTickets(Job j) {
        for (long pos : j.ticketed) {
            ChunkPos cp = new ChunkPos(pos);
            j.level.getChunkSource().chunkMap.getDistanceManager().removeTicket(WORKER_TICKET, cp, j.ticketLevel, cp);
        }
        j.ticketed.clear();
    }

    private void fail(IpcProtocol.Task t, String why) {
        results.accept(new IpcProtocol.Result(t.taskId(), false, why, 0, new byte[0]));
    }
}
