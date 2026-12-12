package io.github.usun3n.dcg.worker;

import com.mojang.datafixers.util.Either;
import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.mixin.ChunkMapAccessor;
import io.github.usun3n.dcg.mixin.ServerChunkCacheInvoker;
import io.github.usun3n.dcg.task.ChunkBatch;
import io.github.usun3n.dcg.worker.ipc.IpcProtocol;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.util.ArrayDeque;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    static final TicketType<ChunkPos> WORKER_TICKET = TicketType.create("dcg_worker", Comparator.comparingLong(ChunkPos::toLong));
    private static final int MAX_WAIT_TICKS = 1200;
    private static final long MAX_INPUT_BATCH_BYTES = 128L * 1024 * 1024;
    private static final long THROUGHPUT_WINDOW_NANOS = 10_000_000_000L;
    private static final boolean FRESH_WORLD = Boolean.getBoolean("dcg.freshWorld");

    private final MinecraftServer server;
    private final ConcurrentLinkedQueue<IpcProtocol.Task> incoming = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> cancels = new ConcurrentLinkedQueue<>();
    private volatile boolean cancelAllRequested;
    private final List<Job> jobs = new ArrayList<>();
    private final Map<ResourceKey<Level>, LongOpenHashSet> reservedChunks = new HashMap<>();
    private final Map<ResourceKey<Level>, LongOpenHashSet> touchedChunks = new HashMap<>();
    private final ArrayDeque<long[]> completedWindow = new ArrayDeque<>();
    private final Consumer<IpcProtocol.Result> results;
    private final ExecutorService sendPool = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "dcg-worker-send");
        th.setDaemon(true);
        return th;
    });
    private final int maxConcurrent;

    private volatile int running;
    private volatile int queued;
    private volatile float chunksPerSec;

    private enum Stage { PREPARE, GENERATE, COLLECT }

    private final class Job {
        final IpcProtocol.Task task;
        final ServerLevel level;
        final long startNanos = System.nanoTime();
        final long[] halo;
        Map<Long, CompoundTag> inputs;
        Stage stage = Stage.PREPARE;
        boolean reserved;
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
            this.halo = computeHalo(task);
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

    /** Cancel all controller-submitted jobs (taskId >= 0), e.g. when controller disconnects. */
    public void cancelAll() {
        cancelAllRequested = true;
    }

    public void shutdown() {
        sendPool.shutdownNow();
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
        return chunksPerSec;
    }

    /** Server thread, every tick. */
    public void tick() {
        if (cancelAllRequested) {
            cancelAllRequested = false;
            incoming.removeIf(t -> t.taskId() >= 0);
            for (Iterator<Job> it = jobs.iterator(); it.hasNext(); ) {
                Job j = it.next();
                if (j.task.taskId() >= 0) {
                    releaseTickets(j);
                    it.remove();
                }
            }
        }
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
                DcgMod.LOGGER.error("[DCG] worker task {} failed", j.task.taskId(), e);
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
            int maxBytes = (int) Math.min((long) t.outputs().length * 4L * 1024 * 1024, MAX_INPUT_BATCH_BYTES);
            for (ChunkBatch.Entry e : ChunkBatch.decode(t.inputs(), maxBytes)) {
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
                LongOpenHashSet dimReserved = reservedChunks.computeIfAbsent(j.level.dimension(), k -> new LongOpenHashSet());
                for (long pos : j.task.outputs()) {
                    if (dimReserved.contains(pos)) {
                        return false; // wait for overlapping local job
                    }
                }
                for (long pos : j.halo) {
                    if (dimReserved.contains(pos)) {
                        return false; // wait for overlapping local job
                    }
                }
                for (long[] set : new long[][] {j.task.outputs(), j.halo}) {
                    for (long pos : set) {
                        if (acc.dcg$getVisibleChunkIfPresent(pos) != null || acc.dcg$getUpdatingChunkIfPresent(pos) != null
                                || acc.dcg$pendingUnloads().containsKey(pos)) {
                            if (++j.waitTicks > MAX_WAIT_TICKS) {
                                fail(j.task, "chunks stayed loaded in the worker");
                                return true;
                            }
                            return false;
                        }
                    }
                }
                for (long pos : j.task.outputs()) {
                    dimReserved.add(pos);
                }
                for (long pos : j.halo) {
                    dimReserved.add(pos);
                }
                j.reserved = true;
                LongOpenHashSet dimTouched = touchedChunks.computeIfAbsent(j.level.dimension(), k -> new LongOpenHashSet());
                for (long pos : j.task.outputs()) {
                    ChunkPos cp = new ChunkPos(pos);
                    chunkMap.write(cp, j.inputs.get(pos)); // null deletes: regenerate from scratch
                    acc.dcg$markPositionReplaceable(cp);
                    dimTouched.add(pos);
                }
                j.inputs = null;
                // Decorations read a little beyond the chunks they may write. Reset the ring just outside the
                // outputs to "never generated" so it is regenerated to its minimal status: the result then no
                // longer depends on what this worker happened to generate there earlier (spec §6A.2, §6A.5).
                for (long pos : j.halo) {
                    int cx = ChunkPos.getX(pos);
                    int cz = ChunkPos.getZ(pos);
                    if (!FRESH_WORLD || dimTouched.contains(pos) || (Math.abs(cx) <= 24 && Math.abs(cz) <= 24)) {
                        ChunkPos cp = new ChunkPos(pos);
                        chunkMap.write(cp, null);
                        acc.dcg$markPositionReplaceable(cp);
                    }
                    dimTouched.add(pos);
                }
                if (FRESH_WORLD && j.halo.length == 0 && j.task.outputs().length > 0) {
                    // Even B1 (CARVERS) causes vanilla to generate neighbor proto-chunks up to HALO chunks away.
                    int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
                    for (long pos : j.task.outputs()) {
                        minX = Math.min(minX, ChunkPos.getX(pos));
                        maxX = Math.max(maxX, ChunkPos.getX(pos));
                        minZ = Math.min(minZ, ChunkPos.getZ(pos));
                        maxZ = Math.max(maxZ, ChunkPos.getZ(pos));
                    }
                    for (int x = minX - HALO; x <= maxX + HALO; x++) {
                        for (int z = minZ - HALO; z <= maxZ + HALO; z++) {
                            dimTouched.add(ChunkPos.asLong(x, z));
                        }
                    }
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
                while (true) {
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
                        continue; // if already cached/ready, advance without waiting a full tick
                    }
                    j.stage = Stage.COLLECT;
                    break;
                }
                return collect(j, acc);
            }
            case COLLECT -> {
                return collect(j, acc);
            }
        }
        return true;
    }

    private boolean collect(Job j, ChunkMapAccessor acc) {
        List<ChunkBatch.Entry> out = new ArrayList<>(j.task.outputs().length);
        for (long pos : j.task.outputs()) {
            ChunkHolder holder = acc.dcg$getUpdatingChunkIfPresent(pos);
            if (holder == null) {
                holder = acc.dcg$getVisibleChunkIfPresent(pos);
            }
            ChunkAccess chunk = holder == null ? null : holder.getLastAvailable();
            if (chunk == null) {
                releaseTickets(j);
                fail(j.task, "output " + new ChunkPos(pos) + " not available");
                return true;
            }
            out.add(new ChunkBatch.Entry(pos, ChunkSerializer.write(j.level, chunk)));
        }
        releaseTickets(j);
        long nowNanos = System.nanoTime();
        long millis = (nowNanos - j.startNanos) / 1_000_000;
        if (j.task.taskId() >= 0) {
            recordThroughput(nowNanos, j.task.outputs().length);
        }
        long taskId = j.task.taskId();
        sendPool.execute(() -> {
            try {
                byte[] batch = ChunkBatch.encode(out);
                results.accept(new IpcProtocol.Result(taskId, true, "", millis, batch));
            } catch (IOException | RuntimeException e) {
                DcgMod.LOGGER.error("[DCG] worker failed to encode result for task {}", taskId, e);
                results.accept(new IpcProtocol.Result(taskId, false, "encode failed: " + e, millis, new byte[0]));
            }
        });
        return true;
    }

    private void recordThroughput(long nowNanos, int chunks) {
        completedWindow.addLast(new long[] {nowNanos, chunks});
        long cutoff = nowNanos - THROUGHPUT_WINDOW_NANOS;
        while (!completedWindow.isEmpty() && completedWindow.peekFirst()[0] < cutoff) {
            completedWindow.pollFirst();
        }
        long total = 0;
        for (long[] entry : completedWindow) {
            total += entry[1];
        }
        long oldest = completedWindow.isEmpty() ? nowNanos : completedWindow.peekFirst()[0];
        double windowSec = Math.max(1.0, (nowNanos - oldest) / 1_000_000_000.0);
        chunksPerSec = (float) (total / windowSec);
    }

    /**
     * How far around the outputs the worker resets its own world before a pregen task. Decorations read
     * beyond what they write, and structure pieces keep placement state in their start chunk (e.g. a
     * mineshaft's "spawner placed" flag), which can be up to 8 chunks away (the structure reference range).
     */
    static final int HALO = Integer.getInteger("dcg.haloRadius", 8);

    /** Pregen only: chunks within {@link #HALO} of the output range but not in it. */
    private static long[] computeHalo(IpcProtocol.Task task) {
        if (task.decorateOrder().length == 0) {
            return new long[0];
        }
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        LongOpenHashSet outputs = new LongOpenHashSet(task.outputs().length);
        for (long pos : task.outputs()) {
            outputs.add(pos);
            minX = Math.min(minX, ChunkPos.getX(pos));
            maxX = Math.max(maxX, ChunkPos.getX(pos));
            minZ = Math.min(minZ, ChunkPos.getZ(pos));
            maxZ = Math.max(maxZ, ChunkPos.getZ(pos));
        }
        LongArrayList out = new LongArrayList();
        for (int x = minX - HALO; x <= maxX + HALO; x++) {
            for (int z = minZ - HALO; z <= maxZ + HALO; z++) {
                long pos = ChunkPos.asLong(x, z);
                if (!outputs.contains(pos)) {
                    out.add(pos);
                }
            }
        }
        return out.toLongArray();
    }

    private void request(Job j, long pos) {
        ChunkPos cp = new ChunkPos(pos);
        j.level.getChunkSource().chunkMap.getDistanceManager().addTicket(WORKER_TICKET, cp, j.ticketLevel, cp);
        j.ticketed.add(pos);
        j.pending.add(((ServerChunkCacheInvoker) j.level.getChunkSource())
                .dcg$getChunkFutureMainThread(cp.x, cp.z, j.target, true));
    }

    private void releaseTickets(Job j) {
        for (long pos : j.ticketed) {
            ChunkPos cp = new ChunkPos(pos);
            j.level.getChunkSource().chunkMap.getDistanceManager().removeTicket(WORKER_TICKET, cp, j.ticketLevel, cp);
        }
        j.ticketed.clear();
        if (j.reserved) {
            j.reserved = false;
            LongOpenHashSet dimReserved = reservedChunks.get(j.level.dimension());
            if (dimReserved != null) {
                for (long pos : j.task.outputs()) {
                    dimReserved.remove(pos);
                }
                for (long pos : j.halo) {
                    dimReserved.remove(pos);
                }
            }
        }
    }

    private void fail(IpcProtocol.Task t, String why) {
        results.accept(new IpcProtocol.Result(t.taskId(), false, why, 0, new byte[0]));
    }
}
