package io.github.usun3n.dcg.task;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.cache.Digest128;
import io.github.usun3n.dcg.config.DcgServerConfig;
import io.github.usun3n.dcg.inject.Injector;
import io.github.usun3n.dcg.mixin.ChunkMapAccessor;
import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.schedule.ChunkRect;
import io.github.usun3n.dcg.schedule.SpiralCursor;
import io.github.usun3n.dcg.schedule.Tiles;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.jetbrains.annotations.Nullable;

/**
 * Scheduling, leases, locks, result handling and injection for B1 and P (spec §3.4, §5, §6A).
 * Server thread only, except where noted.
 */
public final class TaskService {
    private static final int PLAN_INTERVAL_TICKS = 5;
    private static final long STATUS_TIMEOUT_MS = 10_000;
    private static final long TILE_BLACKLIST_MS = 5 * 60_000;
    private static final long UNASSIGNED_B1_TTL_MS = 15_000;
    private static final int MAX_READY_B1 = 64;
    private static final int MAX_PREPARING_PREGEN = 2;
    private static final long MAX_RESULT_BATCH_BYTES = 128L * 1024 * 1024;

    /**
     * Debug (-Ddcg.debug.sameWorkerCheck=true): let the same worker compute a cross-checked task twice.
     * Tests determinism with a single worker; normally a second opinion must come from another worker.
     */
    static final boolean SAME_WORKER_CHECK = Boolean.getBoolean("dcg.debug.sameWorkerCheck");

    public static final String STATUS_CARVERS = ChunkStatus.CARVERS.toString();
    public static final String STATUS_FEATURES = ChunkStatus.FEATURES.toString();

    private final MinecraftServer server;
    private final GeneratedIndex generated;
    private final Injector injector;
    private final Path stateFile;
    private final Random random = new Random();
    private final ExecutorService validatePool = Executors.newFixedThreadPool(2, r -> {
        Thread th = new Thread(r, "dcg-validate");
        th.setDaemon(true);
        return th;
    });

    private final Map<UUID, WorkerInfo> workers = new ConcurrentHashMap<>();
    private final Map<Long, Task> tasks = new LinkedHashMap<>();
    private final Map<ResourceKey<Level>, Long2ObjectOpenHashMap<Task>> locks = new HashMap<>();
    private final Map<UUID, B1Planner.Motion> playerMotions = new HashMap<>();
    private final Long2LongOpenHashMap tileBlacklist = new Long2LongOpenHashMap();
    private final Map<Long, Integer> tileExpirations = new HashMap<>();

    private long nextTaskId;
    private long nextLease;
    private long savedLease;
    private int tick;

    // pregen
    private boolean pregenPaused;
    private SpiralCursor spiral;
    private final ArrayDeque<long[]> pregenRetry = new ArrayDeque<>();
    private boolean pregenFinished;
    private String spiralArea = "";

    // stats
    long injected;
    long injectedChunks;
    long rejected;
    long expired;
    long revoked;
    long mismatches;
    long b1Used;
    /** Results that arrived but could not be injected, by reason (spec §10.1). */
    final Map<Injector.Outcome, Integer> notInjected = new java.util.EnumMap<>(Injector.Outcome.class);

    public static final class WorkerInfo {
        final WorkerLink link;
        boolean accepted;
        String verdict = "pending";
        @Nullable
        DcgMessages.WorkerStatus status;
        long statusMs;
        int violations;
        boolean disabled;
        final Set<Long> inflight = new HashSet<>();
        long completed;
        long completedChunks;

        WorkerInfo(WorkerLink link) {
            this.link = link;
        }

        float throughput() {
            return status == null ? 0f : status.throughput();
        }
    }

    public TaskService(MinecraftServer server, GeneratedIndex generated, Injector injector, Path dcgDir) {
        this.server = server;
        this.generated = generated;
        this.injector = injector;
        this.stateFile = dcgDir.resolve("tasks.properties");
        this.nextTaskId = random.nextLong() & 0x7fffffffffffL;
        loadState();
    }

    // ================================================================== workers

    public void addWorker(WorkerLink link) {
        WorkerInfo prev = workers.get(link.id());
        WorkerInfo next = new WorkerInfo(link);
        if (prev != null) {
            for (long taskId : new ArrayList<>(prev.inflight)) {
                Task t = tasks.get(taskId);
                if (t != null) {
                    dropAssignments(t, link.id(), false);
                }
            }
            next.disabled = prev.disabled;
            next.violations = prev.violations;
            next.completed = prev.completed;
            next.completedChunks = prev.completedChunks;
        }
        workers.put(link.id(), next);
    }

    @Nullable
    public WorkerInfo worker(UUID id) {
        return workers.get(id);
    }

    public Collection<WorkerInfo> workers() {
        return workers.values();
    }

    public void setVerdict(UUID id, boolean accepted, String detail) {
        WorkerInfo w = workers.get(id);
        if (w != null) {
            w.accepted = accepted;
            w.verdict = detail;
        }
    }

    public void onStatus(UUID id, DcgMessages.WorkerStatus status) {
        WorkerInfo w = workers.get(id);
        if (w != null) {
            w.status = status;
            w.statusMs = System.currentTimeMillis();
        }
    }

    public void removeWorker(UUID id) {
        WorkerInfo w = workers.remove(id);
        if (w == null) {
            return;
        }
        for (long taskId : new ArrayList<>(w.inflight)) {
            Task t = tasks.get(taskId);
            if (t != null) {
                dropAssignments(t, id, false);
            }
        }
    }

    public boolean setDisabled(UUID id, boolean disabled) {
        WorkerInfo w = workers.get(id);
        if (w == null) {
            return false;
        }
        w.disabled = disabled;
        if (disabled) {
            revokeAllOf(w);
        } else {
            w.violations = 0;
        }
        return true;
    }

    private boolean usable(WorkerInfo w) {
        return w.accepted && !w.disabled && w.link.connected() && w.status != null && w.status.accepting()
                && System.currentTimeMillis() - w.statusMs < STATUS_TIMEOUT_MS;
    }

    /**
     * How many urgent tasks a worker may hold (spec §5.2 step 4, revised): enough for ~2 s of work at
     * the rate it measured at start-up, never more than it runs concurrently plus a small queue.
     * Then corrected by what the worker reports: idle slots and an empty queue → fill them; a
     * growing queue → hold back.
     */
    int capacity(WorkerInfo w, int chunksPerTask) {
        return TaskCapacity.of(w.status, w.inflight.size(), chunksPerTask);
    }

    // ================================================================== tick

    public void tick() {
        tick++;
        long now = System.currentTimeMillis();
        expireAssignments(now);
        if (tick % PLAN_INTERVAL_TICKS != 0) {
            return;
        }
        tileBlacklist.long2LongEntrySet().removeIf(e -> e.getLongValue() < now);
        dropStaleB1(now);
        if (DcgServerConfig.B1_ENABLED.get() && workers.values().stream().anyMatch(this::usable)) {
            planB1();
        }
        assignUrgent(now);
        hedge(now);
        if (DcgServerConfig.PREGEN_ENABLED.get() && DcgServerConfig.B1_ENABLED.get() && !pregenPaused) {
            planAndAssignPregen(now);
        }
        if (nextLease - savedLease > 64) {
            saveState();
        }
    }

    // ================================================================== B1 planning (§5.2)

    /** Whether a task currently owns this chunk (the streamer then waits instead of generating it). */
    public boolean isLocked(ResourceKey<Level> dim, long pos) {
        Long2ObjectOpenHashMap<Task> dimLocks = locks.get(dim);
        return dimLocks != null && dimLocks.containsKey(pos);
    }

    /**
     * Whether any active task's lock rectangle lies within {@code radius} chunks of {@code (cx, cz)}.
     * Used by the streamer so its FULL tickets do not pull neighbor ChunkHolders across active B1/P tiles.
     */
    public boolean isLockedNear(ResourceKey<Level> dim, int cx, int cz, int radius) {
        for (Task t : tasks.values()) {
            if (t.dimension == dim && t.state != Task.State.DONE && t.state != Task.State.ABANDONED
                    && cx >= t.lock.minX() - radius && cx <= t.lock.maxX() + radius
                    && cz >= t.lock.minZ() - radius && cz <= t.lock.maxZ() + radius) {
                return true;
            }
        }
        return false;
    }

    private long freeUrgentCapacity() {
        int tile = DcgServerConfig.TILE_SIZE.get();
        long free = 0;
        for (WorkerInfo w : workers.values()) {
            if (usable(w)) {
                free += Math.max(0, capacity(w, tile * tile) - w.inflight.size());
            }
        }
        return free;
    }

    private void planB1() {
        long now = System.currentTimeMillis();
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        Set<UUID> online = new HashSet<>(players.size());
        for (ServerPlayer p : players) {
            online.add(p.getUUID());
            playerMotions.computeIfAbsent(p.getUUID(), k -> new B1Planner.Motion())
                    .update(p.level().dimension(), p.getX(), p.getZ(), now);
        }
        playerMotions.keySet().retainAll(online);

        long ready = tasks.values().stream().filter(t -> t.urgent && t.state == Task.State.READY).count();
        // Never create more tasks than workers can pick up soon: unassigned tasks hold locks.
        long limit = Math.min(MAX_READY_B1, freeUrgentCapacity() * 2);
        if (ready >= limit) {
            return;
        }
        int tile = DcgServerConfig.TILE_SIZE.get();
        int horizon = DcgServerConfig.B1_HORIZON_SEC.get();
        int lookahead = DcgServerConfig.LOOKAHEAD_CHUNKS.get();
        int stream = Math.max(2, Math.min(DcgServerConfig.CACHE_STREAM_DISTANCE.get(), server.getPlayerList().getViewDistance()));
        int reach = stream + lookahead;

        Map<ResourceKey<Level>, Map<Long, Double>> tileEta = new HashMap<>();
        for (ServerPlayer p : players) {
            if (p.isSpectator()) {
                continue;
            }
            ResourceKey<Level> dim = p.level().dimension();
            B1Planner.Motion m = playerMotions.get(p.getUUID());
            double vx = m != null ? m.vx() : 0.0;
            double vz = m != null ? m.vz() : 0.0;
            float yaw = p.getYRot() * Mth.DEG_TO_RAD;
            double lookX = -Mth.sin(yaw);
            double lookZ = Mth.cos(yaw);
            int track = ((ChunkMapAccessor) p.serverLevel().getChunkSource().chunkMap).dcg$getViewDistance();
            Map<Long, Double> etas = tileEta.computeIfAbsent(dim, k -> new HashMap<>());
            for (int t = 0; t <= horizon; t += Math.max(1, horizon / 2)) {
                double px = p.getX() + vx * t;
                double pz = p.getZ() + vz * t;
                int cx = BlockPos.containing(px, 0, pz).getX() >> 4;
                int cz = BlockPos.containing(px, 0, pz).getZ() >> 4;
                int tminX = Tiles.tileCoord(cx - reach, tile);
                int tmaxX = Tiles.tileCoord(cx + reach, tile);
                int tminZ = Tiles.tileCoord(cz - reach, tile);
                int tmaxZ = Tiles.tileCoord(cz + reach, tile);
                for (int tx = tminX; tx <= tmaxX; tx++) {
                    for (int tz = tminZ; tz <= tmaxZ; tz++) {
                        double centerX = (tx * tile + tile / 2.0) * 16;
                        double centerZ = (tz * tile + tile / 2.0) * 16;
                        double score = B1Planner.tileScore(p.getX(), p.getZ(), vx, vz, lookX, lookZ,
                                centerX, centerZ, track);
                        etas.merge(ChunkPos.asLong(tx, tz), score, Math::min);
                    }
                }
            }
        }

        List<Object[]> candidates = new ArrayList<>();
        for (Map.Entry<ResourceKey<Level>, Map<Long, Double>> e : tileEta.entrySet()) {
            for (Map.Entry<Long, Double> te : e.getValue().entrySet()) {
                candidates.add(new Object[] {e.getKey(), te.getKey(), te.getValue()});
            }
        }
        candidates.sort(Comparator.comparingDouble(o -> (Double) o[2]));

        long budget = limit - ready;
        for (Object[] c : candidates) {
            if (budget <= 0) {
                break;
            }
            @SuppressWarnings("unchecked")
            ResourceKey<Level> dim = (ResourceKey<Level>) c[0];
            long tkey = (Long) c[1];
            if (tileBlacklist.containsKey(tileKey(dim, tkey))) {
                continue;
            }
            ServerLevel level = server.getLevel(dim);
            if (level == null) {
                continue;
            }
            Task t = createB1(level, ChunkPos.getX(tkey), ChunkPos.getZ(tkey), tile, (Double) c[2]);
            if (t != null) {
                budget--;
            }
        }
    }

    @Nullable
    private Task createB1(ServerLevel level, int tx, int tz, int tile, double eta) {
        ChunkRect rect = Tiles.tileRect(tx, tz, tile);
        ChunkMapAccessor acc = (ChunkMapAccessor) level.getChunkSource().chunkMap;
        Long2ObjectOpenHashMap<Task> dimLocks = locks.computeIfAbsent(level.dimension(), k -> new Long2ObjectOpenHashMap<>());
        LongArrayList outputs = new LongArrayList();
        for (int x = rect.minX(); x <= rect.maxX(); x++) {
            for (int z = rect.minZ(); z <= rect.maxZ(); z++) {
                long pos = ChunkPos.asLong(x, z);
                if (dimLocks.containsKey(pos) || generated.exists(level.dimension(), x, z)
                        || acc.dcg$getUpdatingChunkIfPresent(pos) != null || acc.dcg$getVisibleChunkIfPresent(pos) != null) {
                    continue;
                }
                outputs.add(pos);
            }
        }
        if (outputs.isEmpty()) {
            return null;
        }
        Task t = new Task(nextTaskId++, Task.KIND_B1, level.dimension(), rect, tileKey(level.dimension(), ChunkPos.asLong(tx, tz)), true);
        t.outputs = outputs.toLongArray();
        t.targetStatus = STATUS_CARVERS;
        t.eta = eta;
        for (long pos : t.outputs) {
            t.inputs.put(pos, null);
            dimLocks.put(pos, t);
        }
        try {
            List<ChunkBatch.Entry> in = new ArrayList<>();
            for (long pos : t.outputs) {
                in.add(new ChunkBatch.Entry(pos, null));
            }
            t.inputBatch = ChunkBatch.encode(in);
        } catch (IOException e) {
            release(t);
            return null;
        }
        if (random.nextDouble() < DcgServerConfig.B1_VERIFY_RATE.get()) {
            t.requiredResults = 2; // verified by a second worker before commit (spec §5.4)
        }
        t.state = Task.State.READY;
        tasks.put(t.id, t);
        return t;
    }

    private void dropStaleB1(long now) {
        for (Task t : new ArrayList<>(tasks.values())) {
            if (t.urgent && t.state == Task.State.READY && now - t.createdMs > UNASSIGNED_B1_TTL_MS) {
                abandon(t, false);
            }
        }
    }

    // ================================================================== assignment

    private void assignUrgent(long now) {
        List<Task> ready = new ArrayList<>();
        for (Task t : tasks.values()) {
            if (t.urgent && (t.state == Task.State.READY
                    || (t.state == Task.State.ASSIGNED && t.assignments.size() + t.validating + t.results < t.requiredResults))) {
                ready.add(t);
            }
        }
        ready.sort(Comparator.comparingDouble(t -> t.eta));
        for (Task t : ready) {
            while (t.assignments.size() + t.validating + t.results < t.requiredResults) {
                WorkerInfo w = pickWorker(t, false);
                if (w == null) {
                    settleWithoutSecondOpinion(t);
                    break;
                }
                assign(t, w, now, b1LeaseMs(w, t.outputs.length));
            }
        }
    }

    private long b1LeaseMs(WorkerInfo w, int chunksPerTask) {
        float bench = w.status == null ? 0f : w.status.benchB1();
        return b1LeaseMs(DcgServerConfig.B1_LEASE_MS.get(), w.inflight.size(), chunksPerTask, bench, w.throughput());
    }

    /**
     * Adaptive B1 lease: keeps the configured floor (default 5 s) on fast vanilla worlds, and scales
     * up (capped at 30 s) on heavy terrain modpacks when a worker runs many concurrent tiles so
     * in-flight tiles do not expire just before finishing.
     */
    static long b1LeaseMs(long baseLeaseMs, int inflightCount, int chunksPerTask, float benchB1, float liveThroughput) {
        double rate = benchB1 > 0f ? benchB1 : liveThroughput;
        if (rate <= 0.1) {
            return baseLeaseMs;
        }
        double totalChunks = (long) (inflightCount + 1) * Math.max(1, chunksPerTask);
        long estimatedMs = (long) Math.ceil(totalChunks / Math.max(2.0, rate) * 1500.0);
        return Math.max(baseLeaseMs, Math.min(30_000L, estimatedMs));
    }

    /**
     * No other worker can give a second opinion: verify with what we have. If a result is already in,
     * commit it now (spec §5.4 / §6A.5 degrade to unverified with a single worker).
     */
    private void settleWithoutSecondOpinion(Task t) {
        if (t.requiredResults <= 1 || t.validating > 0 || (t.assignments.isEmpty() && t.digests.isEmpty())) {
            return;
        }
        if (SAME_WORKER_CHECK || hasOtherUsableWorker(t)) {
            return; // someone else can do it once free: wait
        }
        t.requiredResults = 1;
        if (t.firstResult != null && t.state != Task.State.COMMITTING && t.state != Task.State.DONE) {
            ServerLevel level = server.getLevel(t.dimension);
            if (level != null) {
                commit(level, t);
            } else {
                abandon(t, true);
            }
        }
    }

    private void hedge(long now) {
        long after = DcgServerConfig.B1_HEDGE_AFTER_MS.get();
        if (after <= 0) {
            return;
        }
        for (Task t : new ArrayList<>(tasks.values())) {
            if (t.urgent && t.state == Task.State.ASSIGNED && t.assignments.size() == 1 && t.eta < 5.0
                    && now - t.assignments.get(0).issuedMs() > after) {
                WorkerInfo w = pickWorker(t, false);
                if (w != null) {
                    assign(t, w, now, b1LeaseMs(w, t.outputs.length));
                }
            }
        }
    }

    @Nullable
    private WorkerInfo pickWorker(Task t, boolean idleOnly) {
        WorkerInfo best = null;
        double bestLoad = Double.MAX_VALUE;
        for (WorkerInfo w : workers.values()) {
            if (!usable(w) || t.assignedTo(w.link.id())
                    || (t.digests.containsKey(w.link.id()) && !SAME_WORKER_CHECK)) {
                continue;
            }
            if (idleOnly) {
                if (!w.status.idle() || hasUrgent(w)) {
                    continue;
                }
                if (w.inflight.stream().map(tasks::get).anyMatch(x -> x != null && !x.urgent)) {
                    continue; // one pregen task at a time per worker
                }
            } else if (w.inflight.size() >= capacity(w, t.outputs.length)) {
                continue;
            }
            double load = (w.inflight.size() + 1) / Math.max(0.5, w.throughput());
            if (load < bestLoad) {
                bestLoad = load;
                best = w;
            }
        }
        return best;
    }

    /** A usable worker that neither holds nor already returned this task (it may be busy right now). */
    private boolean hasOtherUsableWorker(Task t) {
        for (WorkerInfo w : workers.values()) {
            if (usable(w) && !t.assignedTo(w.link.id()) && !t.digests.containsKey(w.link.id())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasUrgent(WorkerInfo w) {
        return w.inflight.stream().map(tasks::get).anyMatch(x -> x != null && x.urgent);
    }

    private void assign(Task t, WorkerInfo w, long now, long leaseMs) {
        Task.Assignment a = new Task.Assignment(w.link.id(), nextLease++, now, now + leaseMs);
        t.assignments.add(a);
        t.state = Task.State.ASSIGNED;
        w.inflight.add(t.id);
        // An urgent task preempts pregen work on the same worker (spec §6A.4): the client cancels
        // it and declines; here we only make sure locks of pregen leases it overlaps are released.
        if (t.urgent) {
            revokeOverlappingPregen(t);
        }
        w.link.assign(t, a, t.inputBatch);
    }

    private void revokeOverlappingPregen(Task urgent) {
        for (Task t : new ArrayList<>(tasks.values())) {
            if (!t.urgent && t.dimension == urgent.dimension && t.lock.intersects(urgent.lock)
                    && t.state != Task.State.DONE && t.state != Task.State.ABANDONED) {
                abandon(t, true);
                requeuePregen(t);
            }
        }
    }

    // ================================================================== pregen (§6A)

    public void setPregenPaused(boolean paused) {
        this.pregenPaused = paused;
    }

    public boolean pregenPaused() {
        return pregenPaused;
    }

    private void planAndAssignPregen(long now) {
        boolean urgentBacklog = tasks.values().stream().anyMatch(t -> t.urgent && t.state == Task.State.READY);
        if (urgentBacklog) {
            return;
        }
        // assign prepared tiles to idle workers
        for (Task t : new ArrayList<>(tasks.values())) {
            if (t.urgent) {
                continue;
            }
            while (t.state == Task.State.READY
                    || (t.state == Task.State.ASSIGNED && t.assignments.size() + t.validating + t.results < t.requiredResults)) {
                WorkerInfo w = pickWorker(t, true);
                if (w == null) {
                    settleWithoutSecondOpinion(t);
                    break;
                }
                assign(t, w, now, DcgServerConfig.PREGEN_LEASE_MS.get());
            }
        }
        long idle = workers.values().stream().filter(w -> usable(w) && w.status.idle() && w.inflight.isEmpty()).count();
        long pending = tasks.values().stream().filter(t -> !t.urgent
                && (t.state == Task.State.PREPARING || t.state == Task.State.READY)).count();
        if (idle == 0 || pending >= Math.min(MAX_PREPARING_PREGEN, idle)) {
            return;
        }
        long[] next = nextPregenTile();
        if (next != null) {
            preparePregen(next);
        }
    }

    /** {dimIndex, tileX, tileZ} or null when finished / nothing possible now. */
    @Nullable
    private long[] nextPregenTile() {
        if (!pregenRetry.isEmpty()) {
            long[] r = pregenRetry.peekFirst();
            ResourceKey<Level> dim = pregenDims().size() > r[0] ? pregenDims().get((int) r[0]) : null;
            if (dim != null && canLockPregen(dim, (int) r[1], (int) r[2])) {
                return pregenRetry.pollFirst();
            }
            pregenRetry.addLast(pregenRetry.pollFirst());
        }
        String area = pregenArea();
        if (!area.equals(spiralArea)) {
            // The pregen area changed: start the spiral over (done tiles are skipped quickly).
            spiral = new SpiralCursor();
            spiralArea = area;
            pregenFinished = false;
            pregenRetry.clear();
        }
        if (pregenFinished) {
            return null;
        }
        List<ResourceKey<Level>> dims = pregenDims();
        if (dims.isEmpty()) {
            return null;
        }
        int size = DcgServerConfig.PREGEN_TILE_SIZE.get();
        int radiusChunks = DcgServerConfig.PREGEN_RADIUS.get() >> 4;
        int maxRing = radiusChunks / size + 1;
        if (spiral == null) {
            spiral = new SpiralCursor();
        }
        ChunkPos center = pregenCenterChunk();
        int ctx = Tiles.tileCoord(center.x, size);
        int ctz = Tiles.tileCoord(center.z, size);
        for (int guard = 0; guard < 256; guard++) {
            if (spiral.ring() > maxRing) {
                pregenFinished = true;
                DcgMod.LOGGER.info("[DCG] pregen spiral reached radius {} blocks", DcgServerConfig.PREGEN_RADIUS.get());
                return null;
            }
            int tx = ctx + spiral.x();
            int tz = ctz + spiral.z();
            spiral.advance();
            ChunkRect r = Tiles.tileRect(tx, tz, size);
            int cminX = center.x - radiusChunks;
            int cmaxX = center.x + radiusChunks;
            int cminZ = center.z - radiusChunks;
            int cmaxZ = center.z + radiusChunks;
            if (r.maxX() < cminX || r.minX() > cmaxX || r.maxZ() < cminZ || r.minZ() > cmaxZ) {
                continue;
            }
            // one dimension at a time keeps it simple; the first configured is the main one
            int dimIndex = 0;
            if (tileBlacklist.containsKey(tileKey(dims.get(dimIndex), ChunkPos.asLong(tx, tz)))) {
                continue;
            }
            if (!canLockPregen(dims.get(dimIndex), tx, tz)) {
                pregenRetry.addLast(new long[] {dimIndex, tx, tz});
                continue;
            }
            return new long[] {dimIndex, tx, tz};
        }
        return null;
    }

    private boolean canLockPregen(ResourceKey<Level> dim, int tx, int tz) {
        ChunkRect lock = Tiles.pregenLockRange(tx, tz, DcgServerConfig.PREGEN_TILE_SIZE.get());
        Long2ObjectOpenHashMap<Task> dimLocks = locks.computeIfAbsent(dim, k -> new Long2ObjectOpenHashMap<>());
        ServerLevel level = server.getLevel(dim);
        if (level == null) {
            return false;
        }
        ChunkMapAccessor acc = (ChunkMapAccessor) level.getChunkSource().chunkMap;
        for (int x = lock.minX(); x <= lock.maxX(); x++) {
            for (int z = lock.minZ(); z <= lock.maxZ(); z++) {
                long pos = ChunkPos.asLong(x, z);
                if (dimLocks.containsKey(pos) || acc.dcg$getVisibleChunkIfPresent(pos) != null
                        || acc.dcg$getUpdatingChunkIfPresent(pos) != null || acc.dcg$pendingUnloads().containsKey(pos)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void preparePregen(long[] tile) {
        ResourceKey<Level> dim = pregenDims().get((int) tile[0]);
        ServerLevel level = server.getLevel(dim);
        if (level == null) {
            return;
        }
        int size = DcgServerConfig.PREGEN_TILE_SIZE.get();
        int tx = (int) tile[1];
        int tz = (int) tile[2];
        ChunkRect lock = Tiles.pregenLockRange(tx, tz, size);
        Task t = new Task(nextTaskId++, Task.KIND_PREGEN, dim, lock, tileKey(dim, ChunkPos.asLong(tx, tz)), false);
        LongArrayList outputs = new LongArrayList();
        for (int z = lock.minZ(); z <= lock.maxZ(); z++) {
            for (int x = lock.minX(); x <= lock.maxX(); x++) {
                outputs.add(ChunkPos.asLong(x, z));
            }
        }
        t.outputs = outputs.toLongArray();
        t.targetStatus = STATUS_FEATURES;
        Long2ObjectOpenHashMap<Task> dimLocks = locks.computeIfAbsent(dim, k -> new Long2ObjectOpenHashMap<>());
        for (long pos : t.outputs) {
            dimLocks.put(pos, t);
        }
        tasks.put(t.id, t);
        injector.readInputs(level, t.outputs, inputs -> finishPregenPrepare(t, tx, tz, size, inputs), () -> abandon(t, false));
    }

    private void finishPregenPrepare(Task t, int tx, int tz, int size, Map<Long, CompoundTag> inputs) {
        if (t.state != Task.State.PREPARING) {
            return;
        }
        // Reject the whole tile if any chunk in the lock range (interior OR 1-chunk border) has
        // already moved past FEATURES; otherwise the worker would return initialize_light/full and
        // fail server validation.
        for (long pos : t.outputs) {
            CompoundTag tag = inputs.get(pos);
            ChunkStatus status = tag == null ? null : ChunkStatus.byName(tag.getString("Status"));
            if (status != null && status.isOrAfter(ChunkStatus.INITIALIZE_LIGHT)) {
                abandon(t, false);
                return;
            }
        }
        ChunkRect interior = Tiles.tileRect(tx, tz, size);
        LongArrayList order = new LongArrayList();
        for (int z = interior.minZ(); z <= interior.maxZ(); z++) {
            for (int x = interior.minX(); x <= interior.maxX(); x++) {
                long pos = ChunkPos.asLong(x, z);
                CompoundTag tag = inputs.get(pos);
                ChunkStatus status = tag == null ? null : ChunkStatus.byName(tag.getString("Status"));
                if (status == null || !status.isOrAfter(ChunkStatus.FEATURES)) {
                    order.add(pos);
                }
            }
        }
        if (order.isEmpty()) {
            abandon(t, false); // already decorated
            return;
        }
        t.decorateOrder = order.toLongArray();
        List<ChunkBatch.Entry> in = new ArrayList<>();
        for (long pos : t.outputs) {
            CompoundTag tag = inputs.get(pos);
            t.inputs.put(pos, tag);
            in.add(new ChunkBatch.Entry(pos, tag));
        }
        try {
            t.inputBatch = ChunkBatch.encode(in);
        } catch (IOException e) {
            abandon(t, false);
            return;
        }
        if (random.nextDouble() < DcgServerConfig.PREGEN_CROSS_CHECK_RATE.get()) {
            t.requiredResults = 2; // §6A.5: both results must match before injection
        }
        t.state = Task.State.READY;
    }

    private void requeuePregen(Task t) {
        int size = DcgServerConfig.PREGEN_TILE_SIZE.get();
        int tx = Tiles.tileCoord(t.lock.minX() + 1, size);
        int tz = Tiles.tileCoord(t.lock.minZ() + 1, size);
        pregenRetry.addLast(new long[] {0, tx, tz});
    }

    private String pregenArea() {
        return DcgServerConfig.PREGEN_CENTER.get().trim() + "|" + DcgServerConfig.PREGEN_RADIUS.get() + "|"
                + DcgServerConfig.PREGEN_TILE_SIZE.get() + "|" + String.join(",", DcgServerConfig.PREGEN_DIMENSIONS.get());
    }

    /** Restart the spiral from the centre (tiles already done are skipped). */
    public void resetPregen() {
        spiral = new SpiralCursor();
        spiralArea = pregenArea();
        pregenFinished = false;
        pregenRetry.clear();
        saveState();
    }

    private List<ResourceKey<Level>> pregenDims() {
        List<ResourceKey<Level>> out = new ArrayList<>();
        for (String s : DcgServerConfig.PREGEN_DIMENSIONS.get()) {
            ResourceLocation rl = ResourceLocation.tryParse(s);
            if (rl != null) {
                ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, rl);
                if (server.getLevel(key) != null) {
                    out.add(key);
                }
            }
        }
        return out;
    }

    private ChunkPos pregenCenterChunk() {
        String c = DcgServerConfig.PREGEN_CENTER.get().trim();
        if (!c.equalsIgnoreCase("spawn")) {
            String[] parts = c.split(",");
            if (parts.length == 2) {
                try {
                    return new ChunkPos(Integer.parseInt(parts[0].trim()) >> 4, Integer.parseInt(parts[1].trim()) >> 4);
                } catch (NumberFormatException ignored) {
                    // fall through to spawn
                }
            }
        }
        BlockPos spawn = server.overworld().getSharedSpawnPos();
        return new ChunkPos(spawn);
    }

    public String pregenStatus() {
        long active = tasks.values().stream().filter(t -> !t.urgent).count();
        return String.format("pregen: %s spiral=%d ring=%d active=%d retry=%d%s",
                pregenPaused ? "paused" : (DcgServerConfig.PREGEN_ENABLED.get() ? "on" : "off"),
                spiral == null ? 0 : spiral.index(), spiral == null ? 0 : spiral.ring(), active, pregenRetry.size(),
                pregenFinished ? " (finished)" : "");
    }

    // ================================================================== results

    /**
     * A worker returned a result. {@code batch} is the decoded-yet-unvalidated upload.
     */
    public void onResult(UUID workerId, long taskId, long lease, byte[] batch) {
        WorkerInfo w = workers.get(workerId);
        Task t = tasks.get(taskId);
        if (w != null) {
            w.inflight.remove(taskId);
        }
        if (t == null || t.assignment(workerId, lease) == null) {
            return; // stale lease (spec §3.4)
        }
        t.assignments.remove(t.assignment(workerId, lease));
        ServerLevel level = server.getLevel(t.dimension);
        if (level == null) {
            abandon(t, true);
            return;
        }
        if (w == null) {
            if (t.assignments.isEmpty() && t.validating == 0 && t.state == Task.State.ASSIGNED) {
                t.state = Task.State.READY;
            }
            return;
        }
        int maxBytes = (int) Math.min((long) t.outputs.length * 4L * 1024 * 1024, MAX_RESULT_BATCH_BYTES);
        int minSection = level.getMinSection();
        int maxSection = level.getMaxSection();
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        int dataVersion = net.minecraft.SharedConstants.getCurrentVersion().getDataVersion().getVersion();
        long[] outputs = t.outputs;
        long[] decorateOrder = t.decorateOrder;
        int kind = t.kind;
        t.validating++;
        try {
            validatePool.execute(() -> {
                List<ChunkBatch.Entry> entries = null;
                Map<Long, Digest128> digests = null;
                String error = null;
                try {
                    entries = ChunkBatch.decode(batch, maxBytes);
                    digests = validate(minSection, maxSection, biomes, dataVersion, outputs, decorateOrder, kind, entries);
                } catch (IOException | ChunkNbtInspector.InvalidChunkException e) {
                    error = e.getMessage();
                } catch (RuntimeException e) {
                    error = e.toString();
                }
                List<ChunkBatch.Entry> finalEntries = entries;
                Map<Long, Digest128> finalDigests = digests;
                String finalError = error;
                server.execute(() -> finishResult(workerId, taskId, finalEntries, finalDigests, finalError));
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            t.validating--;
        }
    }

    private void finishResult(UUID workerId, long taskId, @Nullable List<ChunkBatch.Entry> entries,
                              @Nullable Map<Long, Digest128> digests, @Nullable String error) {
        WorkerInfo w = workers.get(workerId);
        Task t = tasks.get(taskId);
        if (t != null && t.validating > 0) {
            t.validating--;
        }
        if (error != null) {
            if (w != null) {
                violation(w, "invalid result for task " + taskId + ": " + error);
            }
            rejected++;
            if (t != null && t.state != Task.State.DONE && t.state != Task.State.ABANDONED) {
                t.rejections++;
                if (t.rejections >= 2) {
                    // Avoid a single poisoned task disabling every worker in turn.
                    tileBlacklist.put(t.tileKey, System.currentTimeMillis() + TILE_BLACKLIST_MS);
                    abandon(t, true);
                    return;
                }
                if (t.assignments.isEmpty() && t.validating == 0 && t.state == Task.State.ASSIGNED) {
                    t.state = Task.State.READY;
                }
            }
            return;
        }
        if (t == null || t.state == Task.State.ABANDONED) {
            return;
        }
        ServerLevel level = server.getLevel(t.dimension);
        if (level == null) {
            abandon(t, true);
            return;
        }
        if (w != null) {
            w.completed++;
            w.completedChunks += t.outputs.length;
        }

        // Compare with another worker's result for the same task, if any (hedge / cross-check).
        for (Map.Entry<UUID, Map<Long, Digest128>> other : t.digests.entrySet()) {
            if (!other.getValue().equals(digests)) {
                mismatches++;
                DcgMod.LOGGER.warn("[DCG] result mismatch for task {} between {} and {}: {}", t.id, other.getKey(), workerId,
                        diffPositions(other.getValue(), digests));
                dumpMismatch(t, other.getValue(), digests, entries);
                WorkerInfo ow = workers.get(other.getKey());
                if (ow != null && ow != w) {
                    violation(ow, "result mismatch on task " + t.id);
                }
                if (w != null) {
                    violation(w, "result mismatch on task " + t.id);
                }
                if (t.state != Task.State.DONE) {
                    abandon(t, true);
                    if (!t.urgent) {
                        tileBlacklist.put(t.tileKey, System.currentTimeMillis() + TILE_BLACKLIST_MS);
                    }
                }
                return;
            }
        }
        t.digests.put(workerId, digests);
        t.results++;
        if (t.state == Task.State.DONE || t.state == Task.State.COMMITTING) {
            return; // late duplicate, matched
        }
        if (t.firstResult == null) {
            t.firstResult = entries;
            t.firstResultWorker = workerId;
        }
        if (t.results < t.requiredResults) {
            if (t.assignments.isEmpty() && t.validating == 0) {
                t.state = Task.State.READY; // need another worker
            }
            return;
        }
        commit(level, t);
    }

    private static Map<Long, Digest128> validate(int minSection, int maxSection,
                                                 net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> biomes,
                                                 int dataVersion, long[] outputs, long[] decorateOrder, int kind,
                                                 List<ChunkBatch.Entry> entries)
            throws ChunkNbtInspector.InvalidChunkException {
        Set<Long> expected = new HashSet<>();
        for (long p : outputs) {
            expected.add(p);
        }
        Set<Long> interior = new HashSet<>();
        for (long p : decorateOrder) {
            interior.add(p);
        }
        Map<Long, Digest128> out = new HashMap<>();
        for (ChunkBatch.Entry e : entries) {
            if (!expected.remove(e.pos()) || e.data() == null) {
                throw new ChunkNbtInspector.InvalidChunkException("unexpected or empty chunk " + new ChunkPos(e.pos()));
            }
            Set<String> statuses;
            if (kind == Task.KIND_B1) {
                statuses = Set.of(STATUS_CARVERS);
            } else if (interior.contains(e.pos())) {
                statuses = Set.of(STATUS_FEATURES);
            } else {
                statuses = Set.of(STATUS_CARVERS, STATUS_FEATURES);
            }
            ChunkNbtInspector.Expectation ex = new ChunkNbtInspector.Expectation(
                    minSection, maxSection, dataVersion, statuses,
                    name -> {
                        ResourceLocation rl = ResourceLocation.tryParse(name);
                        return rl != null && BuiltInRegistries.BLOCK.containsKey(rl);
                    },
                    id -> {
                        ResourceLocation rl = ResourceLocation.tryParse(id);
                        return rl != null && biomes.containsKey(rl);
                    },
                    id -> {
                        ResourceLocation rl = ResourceLocation.tryParse(id);
                        return rl != null && BuiltInRegistries.ENTITY_TYPE.containsKey(rl)
                                && BuiltInRegistries.ENTITY_TYPE.get(rl) != EntityType.PLAYER;
                    },
                    kind == Task.KIND_PREGEN);
            out.put(e.pos(), ChunkNbtInspector.inspect(ChunkPos.getX(e.pos()), ChunkPos.getZ(e.pos()), e.data(), ex));
        }
        if (!expected.isEmpty()) {
            throw new ChunkNbtInspector.InvalidChunkException(expected.size() + " output chunks missing");
        }
        return out;
    }

    private void commit(ServerLevel level, Task t) {
        boolean allowPartial = t.kind == Task.KIND_B1;
        Map<Long, CompoundTag> results = new HashMap<>();
        for (ChunkBatch.Entry e : t.firstResult) {
            if (!allowPartial || !t.revokedChunks.contains(e.pos())) {
                results.put(e.pos(), e.data());
            }
        }
        if (results.isEmpty()) {
            revoked++;
            abandon(t, true);
            return;
        }
        t.state = Task.State.COMMITTING;
        injector.commit(level, t.inputs, results, () -> t.state == Task.State.COMMITTING, allowPartial,
                pos -> !allowPartial || !t.revokedChunks.contains(pos), (outcome, written) -> {
            if (outcome == Injector.Outcome.INJECTED) {
                injected++;
                injectedChunks += written.size();
                for (long pos : written) {
                    generated.markPresent(t.dimension, pos);
                }
                t.state = Task.State.DONE;
                revokeOthers(t);
                release(t);
                tasks.remove(t.id);
                tileExpirations.remove(t.tileKey);
            } else {
                DcgMod.LOGGER.debug("[DCG] task {} not injected: {}", t.id, outcome);
                notInjected.merge(outcome, 1, Integer::sum);
                if (t.state == Task.State.COMMITTING) {
                    abandon(t, true);
                }
                if (!t.urgent && outcome != Injector.Outcome.ERROR) {
                    requeuePregen(t);
                }
            }
        });
    }

    /**
     * Spec §9.3: keep both versions of each differing chunk in {@code world/dcg/mismatch/} so the cause
     * (a fingerprint gap or non-determinism) can be found.
     */
    private void dumpMismatch(Task t, Map<Long, Digest128> a, Map<Long, Digest128> b, List<ChunkBatch.Entry> second) {
        if (t.firstResult == null) {
            return;
        }
        Path dir = stateFile.getParent().resolve("mismatch");
        try {
            Files.createDirectories(dir);
            Map<Long, CompoundTag> first = new HashMap<>();
            for (ChunkBatch.Entry e : t.firstResult) {
                first.put(e.pos(), e.data());
            }
            for (ChunkBatch.Entry e : second) {
                if (a.get(e.pos()) != null && !a.get(e.pos()).equals(b.get(e.pos()))) {
                    ChunkPos cp = new ChunkPos(e.pos());
                    String base = t.id + "_" + cp.x + "_" + cp.z;
                    if (first.get(e.pos()) != null) {
                        net.minecraft.nbt.NbtIo.writeCompressed(first.get(e.pos()), dir.resolve(base + "_a.nbt").toFile());
                    }
                    net.minecraft.nbt.NbtIo.writeCompressed(e.data(), dir.resolve(base + "_b.nbt").toFile());
                }
            }
        } catch (IOException ex) {
            DcgMod.LOGGER.warn("[DCG] could not dump mismatch", ex);
        }
    }

    private static String diffPositions(Map<Long, Digest128> a, Map<Long, Digest128> b) {
        List<String> diff = new ArrayList<>();
        for (Map.Entry<Long, Digest128> e : a.entrySet()) {
            if (!e.getValue().equals(b.get(e.getKey()))) {
                diff.add(new ChunkPos(e.getKey()).toString());
            }
        }
        return diff.size() > 8 ? diff.subList(0, 8) + "…(" + diff.size() + ")" : diff.toString();
    }

    public void onDecline(UUID workerId, long taskId, long lease, int reason) {
        Task t = tasks.get(taskId);
        WorkerInfo w = workers.get(workerId);
        if (w != null) {
            w.inflight.remove(taskId);
        }
        if (t == null) {
            return;
        }
        Task.Assignment a = t.assignment(workerId, lease);
        if (a != null) {
            t.assignments.remove(a);
            if (t.assignments.isEmpty() && t.validating == 0 && t.state == Task.State.ASSIGNED) {
                t.state = Task.State.READY;
            }
        }
    }

    // ================================================================== revocation (§3.4)

    /** A ChunkHolder appeared: the server needs this chunk now. */
    public void onHolderCreated(ResourceKey<Level> dim, long pos) {
        Long2ObjectOpenHashMap<Task> dimLocks = locks.get(dim);
        if (dimLocks == null) {
            return;
        }
        Task t = dimLocks.get(pos);
        if (t == null || t.state == Task.State.DONE) {
            return;
        }
        if (t.kind == Task.KIND_B1) {
            // B1 stops at CARVERS so chunks are independent: release only the claimed chunk and
            // keep the rest of the tile alive unless every chunk has been claimed.
            dimLocks.remove(pos, t);
            t.revokedChunks.add(pos);
            if (t.revokedChunks.size() < t.outputs.length) {
                return;
            }
        }
        revoked++;
        boolean wasPregen = !t.urgent;
        abandon(t, true);
        if (wasPregen) {
            requeuePregen(t);
        }
    }

    private void expireAssignments(long now) {
        for (Task t : new ArrayList<>(tasks.values())) {
            boolean any = false;
            for (Task.Assignment a : new ArrayList<>(t.assignments)) {
                if (now > a.deadlineMs()) {
                    any = true;
                    t.assignments.remove(a);
                    WorkerInfo w = workers.get(a.worker());
                    if (w != null) {
                        w.inflight.remove(t.id);
                        w.link.revoke(new long[] {t.id});
                    }
                    expired++;
                }
            }
            if (any && t.assignments.isEmpty() && t.validating == 0 && t.state == Task.State.ASSIGNED) {
                t.expirations++;
                int count = tileExpirations.merge(t.tileKey, 1, Integer::sum);
                if (t.expirations >= 3 || count >= 3) {
                    // Spec §8: the server keeps this tile.
                    tileBlacklist.put(t.tileKey, now + TILE_BLACKLIST_MS);
                    tileExpirations.remove(t.tileKey);
                    abandon(t, false);
                } else {
                    t.state = Task.State.READY;
                }
            }
        }
    }

    private void revokeOthers(Task t) {
        for (Task.Assignment a : t.assignments) {
            WorkerInfo w = workers.get(a.worker());
            if (w != null) {
                w.inflight.remove(t.id);
                w.link.revoke(new long[] {t.id});
            }
        }
        t.assignments.clear();
    }

    private void dropAssignments(Task t, UUID worker, boolean notify) {
        for (Task.Assignment a : new ArrayList<>(t.assignments)) {
            if (a.worker().equals(worker)) {
                t.assignments.remove(a);
                WorkerInfo w = workers.get(worker);
                if (w != null) {
                    w.inflight.remove(t.id);
                    if (notify) {
                        w.link.revoke(new long[] {t.id});
                    }
                }
            }
        }
        if (t.assignments.isEmpty() && t.validating == 0 && t.state == Task.State.ASSIGNED) {
            t.state = Task.State.READY;
        }
    }

    private void revokeAllOf(WorkerInfo w) {
        for (long id : new ArrayList<>(w.inflight)) {
            Task t = tasks.get(id);
            if (t != null) {
                dropAssignments(t, w.link.id(), true);
            }
        }
    }

    private void abandon(Task t, boolean notify) {
        if (notify) {
            revokeOthers(t);
        } else {
            for (Task.Assignment a : t.assignments) {
                WorkerInfo w = workers.get(a.worker());
                if (w != null) {
                    w.inflight.remove(t.id);
                }
            }
            t.assignments.clear();
        }
        t.state = Task.State.ABANDONED;
        release(t);
        tasks.remove(t.id);
    }

    private void release(Task t) {
        Long2ObjectOpenHashMap<Task> dimLocks = locks.get(t.dimension);
        if (dimLocks == null) {
            return;
        }
        for (long pos : t.outputs) {
            dimLocks.remove(pos, t);
        }
    }

    private void violation(WorkerInfo w, String what) {
        w.violations++;
        DcgMod.LOGGER.warn("[DCG] worker {} violation {}/3: {}", w.link.name(), w.violations, what);
        if (w.violations >= 3 && !w.disabled) {
            w.disabled = true;
            revokeAllOf(w);
            Component msg = Component.literal("[DCG] stopped assigning tasks to " + w.link.name() + " after 3 violations");
            for (ServerPlayer op : server.getPlayerList().getPlayers()) {
                if (server.getPlayerList().isOp(op.getGameProfile())) {
                    op.sendSystemMessage(msg);
                }
            }
            DcgMod.LOGGER.warn(msg.getString());
        }
    }

    // ================================================================== misc

    private static long tileKey(ResourceKey<Level> dim, long tile) {
        return tile * 31 + dim.location().hashCode();
    }

    public String statsLine() {
        long active = tasks.size();
        long assigned = tasks.values().stream().filter(t -> t.state == Task.State.ASSIGNED).count();
        return String.format("tasks: active=%d assigned=%d injected=%d (%d chunks) rejected=%d expired=%d revoked=%d mismatch=%d notInjected=%s",
                active, assigned, injected, injectedChunks, rejected, expired, revoked, mismatches, notInjected);
    }

    public List<String> workerLines() {
        List<String> out = new ArrayList<>();
        for (WorkerInfo w : workers.values()) {
            DcgMessages.WorkerStatus s = w.status;
            out.add(String.format("%s: %s%s verdict=%s threads=%d maxJobs=%d bench(B1=%.0f/s pregen=%.0f/s) tput=%.1f/s"
                            + " inflight=%d/%d queued=%d done=%d (%d chunks) violations=%d%s",
                    w.link.name(), w.accepted ? "accepted" : "not-accepted", w.disabled ? " DISABLED" : "",
                    w.verdict, s == null ? 0 : s.threads(), s == null ? 0 : s.maxJobs(),
                    s == null ? 0f : s.benchB1(), s == null ? 0f : s.benchPregen(), w.throughput(),
                    w.inflight.size(), capacity(w, DcgServerConfig.TILE_SIZE.get() * DcgServerConfig.TILE_SIZE.get()),
                    s == null ? 0 : s.queued(), w.completed, w.completedChunks, w.violations,
                    s != null && s.idle() ? " idle" : ""));
        }
        return out;
    }

    /** Player-friendly summary of active workers, current task share, speed and compact session total. */
    public List<Component> workerSummaryComponents() {
        List<WorkerInfo> active = new ArrayList<>();
        int totalThreads = 0;
        int totalInflight = 0;
        for (WorkerInfo w : workers.values()) {
            if (w.accepted && !w.disabled && w.link.connected()) {
                active.add(w);
                if (w.status != null) {
                    totalThreads += w.status.threads();
                }
                totalInflight += w.inflight.size();
            }
        }
        if (active.isEmpty()) {
            return List.of(Component.translatable("command.dcg.workers.empty"));
        }
        active.sort(Comparator.<WorkerInfo>comparingInt(w -> w.inflight.size())
                .thenComparingLong(w -> w.completedChunks).reversed());
        List<Component> out = new ArrayList<>(active.size() + 1);
        out.add(Component.translatable("command.dcg.workers.header", active.size(), totalThreads, totalInflight));
        int tileChunks = DcgServerConfig.TILE_SIZE.get() * DcgServerConfig.TILE_SIZE.get();
        for (WorkerInfo w : active) {
            int inflight = w.inflight.size();
            int cap = capacity(w, tileChunks);
            float rate = w.throughput() > 0.1f ? w.throughput() : (w.status == null ? 0f : w.status.benchB1());
            String rateStr = String.format("%.1f", rate);
            String doneStr = formatCount(w.completedChunks);
            if (totalInflight > 0) {
                int pct = Math.round(100f * inflight / totalInflight);
                out.add(Component.translatable("command.dcg.workers.entry",
                        w.link.name(), inflight, cap, pct, rateStr, doneStr));
            } else {
                out.add(Component.translatable("command.dcg.workers.entry_idle",
                        w.link.name(), inflight, cap, rateStr, doneStr));
            }
        }
        return out;
    }

    static String formatCount(long n) {
        if (n >= 1_000_000L) {
            return String.format("%.1fM", n / 1_000_000.0);
        }
        if (n >= 1_000L) {
            return String.format("%.1fk", n / 1_000.0);
        }
        return Long.toString(n);
    }

    private void loadState() {
        Properties p = new Properties();
        if (Files.exists(stateFile)) {
            try (InputStream in = Files.newInputStream(stateFile)) {
                p.load(in);
            } catch (IOException e) {
                DcgMod.LOGGER.warn("[DCG] could not read {}", stateFile, e);
            }
        }
        // Leases restart above anything possibly issued before a crash.
        nextLease = Long.parseLong(p.getProperty("nextLease", "1")) + 1024;
        savedLease = nextLease;
        long spiralIndex = Long.parseLong(p.getProperty("pregenSpiral", "0"));
        spiral = spiralIndex > 0 ? SpiralCursor.at(spiralIndex) : new SpiralCursor();
        spiralArea = p.getProperty("pregenArea", "");
        pregenPaused = Boolean.parseBoolean(p.getProperty("pregenPaused", "false"));
    }

    public void saveState() {
        Properties p = new Properties();
        p.setProperty("nextLease", Long.toString(nextLease));
        // Resume a little before the cursor: tiles in flight at shutdown are revisited (and skipped if done).
        p.setProperty("pregenSpiral", Long.toString(spiral == null ? 0 : Math.max(0, spiral.index() - 16)));
        p.setProperty("pregenPaused", Boolean.toString(pregenPaused));
        p.setProperty("pregenArea", spiralArea);
        try {
            Files.createDirectories(stateFile.getParent());
            Path tmp = stateFile.resolveSibling("tasks.properties.tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                p.store(out, "dcg task state");
            }
            Files.move(tmp, stateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            savedLease = nextLease;
        } catch (IOException e) {
            DcgMod.LOGGER.warn("[DCG] could not write {}", stateFile, e);
        }
    }

    public void shutdown() {
        validatePool.shutdownNow();
        for (Task t : new ArrayList<>(tasks.values())) {
            abandon(t, true);
        }
        saveState();
    }
}
