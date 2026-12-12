package io.github.usun3n.dcg.client;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.cache.Digest128;
import io.github.usun3n.dcg.config.DcgClientConfig;
import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.net.DcgNetwork;
import io.github.usun3n.dcg.task.Task;
import io.github.usun3n.dcg.worker.ipc.IpcProtocol;
import io.github.usun3n.dcg.worker.ipc.WorkerClient;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraftforge.network.ConnectionData;
import net.minecraftforge.network.NetworkHooks;

/**
 * Client side of B1/P (spec §3.3, §6A.4, §6A.6): brings up the worker, reports its fingerprint,
 * relays tasks between the server and the worker, and reports status every 2 s.
 * Main thread unless noted.
 */
public final class WorkerManager {
    public enum State { OFF, WAIT_BUNDLE, NEED_CONSENT, INSTALLING, STARTING, CONNECTING, VERIFYING, ACCEPTED, REJECTED, FAILED }

    /** Bundle hash + server mod set -> worker log, for starts that failed in this game session. */
    private static final Map<String, String> FAILED_STARTS = new ConcurrentHashMap<>();

    private final Minecraft mc = Minecraft.getInstance();
    private final WorkerInstaller installer;
    private final DcgMessages.Hello hello;
    private volatile State state = State.OFF;
    private String detail = "";

    private ByteArrayOutputStream bundleBuf;
    private int bundleNext;
    private Path bundlePath;

    private volatile WorkerClient client;
    private volatile Process process;
    private volatile boolean closed;

    private record Inflight(long lease, boolean urgent) {
    }

    private static final class Download {
        final byte[][] parts;
        int received;

        Download(int total) {
            this.parts = new byte[total][];
        }
    }

    private final Map<Long, Inflight> inflight = new ConcurrentHashMap<>();
    private final Map<Long, Download> downloads = new HashMap<>();
    private final Map<Long, DcgMessages.Assign> waitingForDownload = new HashMap<>();

    private volatile IpcProtocol.Status workerStatus = new IpcProtocol.Status(0, 0, 0f, 0, 0, 1, 0f, 0f);
    private long lastUrgentMs = System.currentTimeMillis();
    private long lastInputMs = System.currentTimeMillis();
    private int tick;
    private long nextUploadId = System.nanoTime();
    private final BatteryMonitor battery = new BatteryMonitor();

    WorkerManager(DcgMessages.Hello hello) {
        this.hello = hello;
        this.installer = new WorkerInstaller(mc.gameDirectory.toPath());
    }

    public State state() {
        return state;
    }

    public String detail() {
        return detail;
    }

    private void set(State s, String d) {
        state = s;
        detail = d;
        DcgMod.LOGGER.info("[DCG] worker: {} {}", s, d);
    }

    // ------------------------------------------------------------------ bring-up

    void begin() {
        String external = DcgClientConfig.WORKER_EXTERNAL_ADDRESS.get().trim();
        if (!external.isEmpty()) {
            int colon = external.lastIndexOf(':');
            String host = colon < 0 ? "127.0.0.1" : external.substring(0, colon);
            int port = Integer.parseInt(external.substring(colon + 1));
            connect(host, port, DcgClientConfig.WORKER_EXTERNAL_TOKEN.get());
            return;
        }
        String hex = HexFormat.of().formatHex(hello.bundleHash());
        bundlePath = installer.bundleFile(hex);
        if (Files.exists(bundlePath)) {
            afterBundle();
        } else {
            set(State.WAIT_BUNDLE, hello.bundleSize() / 1024 + " KiB");
            bundleBuf = new ByteArrayOutputStream((int) Math.min(hello.bundleSize(), 64 << 20));
            bundleNext = 0;
            DcgNetwork.sendToServer(new DcgMessages.BundleRequest(hello.bundleHash()));
        }
    }

    void onBundleChunk(DcgMessages.BundleChunk m) {
        if (state != State.WAIT_BUNDLE || bundleBuf == null || m.index() != bundleNext) {
            return;
        }
        bundleBuf.writeBytes(m.data());
        bundleNext++;
        if (bundleNext < m.total()) {
            return;
        }
        byte[] data = bundleBuf.toByteArray();
        bundleBuf = null;
        String expect = HexFormat.of().formatHex(hello.bundleHash());
        if (!io.github.usun3n.dcg.fingerprint.Fingerprint.sha(data).equals(expect)) {
            set(State.FAILED, "bundle hash mismatch");
            return;
        }
        try {
            Files.createDirectories(bundlePath.getParent());
            Files.write(bundlePath, data);
        } catch (IOException e) {
            set(State.FAILED, "could not save bundle: " + e);
            return;
        }
        afterBundle();
    }

    private void afterBundle() {
        if (!installer.hasConsent()) {
            set(State.NEED_CONSENT, "");
            mc.setScreen(new WorkerConsentScreen(mc.screen, this::onConsent));
            return;
        }
        installAndLaunch();
    }

    private void onConsent(boolean agreed) {
        if (!agreed) {
            set(State.OFF, "EULA not accepted; worker disabled for this session");
            return;
        }
        try {
            installer.recordConsent();
        } catch (IOException e) {
            set(State.FAILED, e.toString());
            return;
        }
        installAndLaunch();
    }

    private void installAndLaunch() {
        ConnectionData data = mc.getConnection() == null ? null : NetworkHooks.getConnectionData(mc.getConnection().getConnection());
        List<String> serverMods = data == null ? List.of() : new ArrayList<>(data.getModList());
        int memory = DcgClientConfig.WORKER_MEMORY_MB.get();
        int threads = maxThreads();
        boolean keep = DcgClientConfig.WORKER_KEEP_WORLD.get();
        String hex = HexFormat.of().formatHex(hello.bundleHash());
        UUID worldId = hello.worldId();
        String failureKey = hex + "|" + String.join(",", new java.util.TreeSet<>(serverMods));
        String previous = FAILED_STARTS.get(failureKey);
        if (previous != null) {
            // Same bundle and mod set already failed in this game session: do not spend another ~30 s on it.
            set(State.FAILED, "not retried: " + previous);
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.translatable("message.dcg.worker.not_retried", previous), false);
            }
            return;
        }
        Thread t = new Thread(() -> {
            try {
                if (closed || state == State.OFF) {
                    return;
                }
                if (!installer.installed()) {
                    mc.execute(() -> {
                        if (!closed) {
                            set(State.INSTALLING, "first run: installing the worker server");
                        }
                    });
                    installer.install(msg -> mc.execute(() -> detail = msg));
                }
                if (closed || state == State.OFF) {
                    return;
                }
                mc.execute(() -> {
                    if (!closed) {
                        set(State.STARTING, "");
                    }
                });
                WorkerInstaller.Launched l = installer.launch(worldId, bundlePath, hex, serverMods, memory, threads, keep);
                if (closed || state == State.OFF) {
                    l.process().destroyForcibly();
                    return;
                }
                process = l.process();
                int port = l.port().get(5, TimeUnit.MINUTES);
                if (closed || state == State.OFF) {
                    return;
                }
                mc.execute(() -> connect("127.0.0.1", port, l.token()));
            } catch (Exception e) {
                if (closed || state == State.OFF) {
                    return;
                }
                Throwable cause = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
                String msg = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                Component chat;
                if (cause instanceof WorkerInstaller.WorkerStartException ws) {
                    DcgMod.LOGGER.warn("[DCG] worker start failed: {}", msg);
                    String reason = ws.reason() == null ? "unknown cause" : ws.reason();
                    String log = displayPath(ws.log());
                    FAILED_STARTS.put(failureKey, log);
                    chat = Component.translatable("message.dcg.worker.failed", reason, log);
                } else {
                    DcgMod.LOGGER.error("[DCG] worker start failed", cause);
                    chat = Component.translatable("message.dcg.worker.unavailable", msg);
                }
                mc.execute(() -> {
                    set(State.FAILED, msg);
                    if (mc.player != null) {
                        mc.player.displayClientMessage(Component.empty(), true);
                        mc.player.displayClientMessage(chat, false);
                    }
                });
            }
        }, "dcg-worker-launch");
        t.setDaemon(true);
        t.start();
    }

    /** Path relative to the game directory when possible, for chat. */
    private String displayPath(Path p) {
        Path game = mc.gameDirectory.toPath().toAbsolutePath().normalize();
        Path abs = p.toAbsolutePath().normalize();
        return (abs.startsWith(game) ? game.relativize(abs) : abs).toString().replace('\\', '/');
    }

    private void connect(String host, int port, String token) {
        if (closed || state == State.OFF) {
            return;
        }
        set(State.CONNECTING, host + ":" + port);
        try {
            client = WorkerClient.connect(host, port, token, new WorkerClient.Listener() {
                @Override
                public void onReady(Map<String, String> ready) {
                    Map<String, String> fp = new java.util.LinkedHashMap<>(ready);
                    if (!DcgClientConfig.WORKER_EXTERNAL_ADDRESS.get().trim().isEmpty()) {
                        // Development: an external worker was not started from this server's bundle.
                        DcgMod.LOGGER.warn("[DCG] external worker: assuming it matches the server's worldgen bundle");
                        fp.put("bundle", HexFormat.of().formatHex(hello.bundleHash()));
                    }
                    String[] names = fp.keySet().toArray(new String[0]);
                    String[] hashes = new String[names.length];
                    for (int i = 0; i < names.length; i++) {
                        hashes[i] = fp.get(names[i]);
                    }
                    mc.execute(() -> {
                        set(State.VERIFYING, "");
                        DcgNetwork.sendToServer(new DcgMessages.FingerprintReport(names, hashes));
                    });
                }

                @Override
                public void onStatus(IpcProtocol.Status st) {
                    workerStatus = st;
                }

                @Override
                public void onResult(IpcProtocol.Result r) {
                    mc.execute(() -> handleResult(r));
                }

                @Override
                public void onClosed(String reason) {
                    mc.execute(() -> {
                        if (state != State.OFF) {
                            set(State.FAILED, "worker connection closed: " + reason);
                            declineAll(DcgMessages.TaskDecline.WORKER_DOWN);
                        }
                    });
                }
            });
        } catch (IOException e) {
            set(State.FAILED, "cannot connect to worker: " + e.getMessage());
        }
    }

    void onVerdict(DcgMessages.FingerprintVerdict m) {
        if (m.accepted()) {
            set(State.ACCEPTED, "");
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.empty(), true);
                mc.player.displayClientMessage(Component.translatable("message.dcg.worker.ready"), false);
            }
        } else {
            set(State.REJECTED, m.detail());
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.empty(), true);
                mc.player.displayClientMessage(Component.translatable("message.dcg.worker.rejected", m.detail()), false);
            }
        }
    }

    // ------------------------------------------------------------------ relay

    void onAssign(DcgMessages.Assign m) {
        if (m.downloadId() != 0) {
            Download d = downloads.get(m.downloadId());
            if (d == null || d.received < d.parts.length) {
                waitingForDownload.put(m.downloadId(), m);
                return;
            }
            downloads.remove(m.downloadId());
            forward(m, join(d.parts));
            return;
        }
        forward(m, m.inlineInputs());
    }

    void onDownloadFragment(DcgMessages.DownloadFragment m) {
        if (m.total() <= 0 || m.total() > 1024 || m.index() < 0 || m.index() >= m.total()) {
            return;
        }
        Download d = downloads.computeIfAbsent(m.downloadId(), k -> new Download(m.total()));
        if (d.parts.length != m.total()) {
            downloads.remove(m.downloadId());
            waitingForDownload.remove(m.downloadId());
            return;
        }
        if (d.parts[m.index()] == null) {
            d.parts[m.index()] = m.data();
            d.received++;
        }
        if (d.received < d.parts.length) {
            return;
        }
        DcgMessages.Assign waiting = waitingForDownload.remove(m.downloadId());
        if (waiting != null) {
            downloads.remove(m.downloadId());
            forward(waiting, join(d.parts));
        }
    }

    private static byte[] join(byte[][] parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private void forward(DcgMessages.Assign m, byte[] inputs) {
        WorkerClient c = client;
        if (state != State.ACCEPTED || c == null || !c.connected()) {
            DcgNetwork.sendToServer(new DcgMessages.TaskDecline(m.taskId(), m.lease(), DcgMessages.TaskDecline.WORKER_DOWN));
            return;
        }
        if (m.urgent()) {
            lastUrgentMs = System.currentTimeMillis();
            // Urgent work preempts pregen immediately (spec §6A.4).
            for (Map.Entry<Long, Inflight> e : new ArrayList<>(inflight.entrySet())) {
                if (!e.getValue().urgent()) {
                    c.cancel(e.getKey());
                    inflight.remove(e.getKey());
                    DcgNetwork.sendToServer(new DcgMessages.TaskDecline(e.getKey(), e.getValue().lease(),
                            DcgMessages.TaskDecline.PREEMPTED));
                }
            }
        }
        inflight.put(m.taskId(), new Inflight(m.lease(), m.urgent()));
        try {
            c.assign(new IpcProtocol.Task(m.taskId(), m.kind(), m.dimension().toString(), m.targetStatus(),
                    m.outputs(), m.decorateOrder(), inputs));
        } catch (IOException e) {
            inflight.remove(m.taskId());
            DcgNetwork.sendToServer(new DcgMessages.TaskDecline(m.taskId(), m.lease(), DcgMessages.TaskDecline.WORKER_DOWN));
        }
    }

    void onRevoke(DcgMessages.LeaseRevoke m) {
        WorkerClient c = client;
        for (long id : m.taskIds()) {
            if (inflight.remove(id) != null && c != null) {
                c.cancel(id);
            }
        }
    }

    private void handleResult(IpcProtocol.Result r) {
        Inflight f = inflight.remove(r.taskId());
        if (f == null) {
            return; // revoked or preempted
        }
        if (!r.ok()) {
            DcgMod.LOGGER.warn("[DCG] worker task {} failed: {}", r.taskId(), r.error());
            DcgNetwork.sendToServer(new DcgMessages.TaskDecline(r.taskId(), f.lease(), DcgMessages.TaskDecline.INTERNAL_ERROR));
            return;
        }
        byte[] data = r.chunks();
        long uploadId = nextUploadId++;
        int size = DcgNetwork.UPLOAD_FRAGMENT_BYTES;
        int total = Math.max(1, (data.length + size - 1) / size);
        for (int i = 0; i < total; i++) {
            DcgNetwork.sendToServer(new DcgMessages.UploadFragment(uploadId, i, total,
                    java.util.Arrays.copyOfRange(data, i * size, Math.min(data.length, (i + 1) * size))));
        }
        Digest128 d = Digest128.of(data);
        DcgNetwork.sendToServer(new DcgMessages.UploadComplete(uploadId, r.taskId(), f.lease(), d.hi(), d.lo()));
    }

    private void declineAll(int reason) {
        for (Map.Entry<Long, Inflight> e : new ArrayList<>(inflight.entrySet())) {
            DcgNetwork.sendToServer(new DcgMessages.TaskDecline(e.getKey(), e.getValue().lease(), reason));
        }
        inflight.clear();
    }

    // ------------------------------------------------------------------ status (§6A.6)

    void noteInput() {
        lastInputMs = System.currentTimeMillis();
    }

    void tick() {
        tick++;
        if (tick % 10 == 0 && mc.player != null) {
            Component bar = startupProgressMessage();
            if (bar != null) {
                mc.player.displayClientMessage(bar, true);
            }
        }
        if (tick % 40 != 0 || state != State.ACCEPTED) {
            return;
        }
        int fps = mc.getFps();
        int floor = DcgClientConfig.WORKER_FPS_FLOOR.get();
        long now = System.currentTimeMillis();
        boolean accepting = fps >= floor || mc.isPaused();
        boolean idle = accepting
                && now - lastUrgentMs > DcgClientConfig.PREGEN_IDLE_DELAY_SEC.get() * 1000L
                && (fps >= floor + 10 || mc.isPaused())
                && (DcgClientConfig.PREGEN_ON_BATTERY.get() || !battery.onBattery());
        if (!accepting) {
            // Below the FPS floor: hand back what is not started yet (spec §8).
            WorkerClient c = client;
            for (Map.Entry<Long, Inflight> e : new ArrayList<>(inflight.entrySet())) {
                if (!e.getValue().urgent() && c != null) {
                    c.cancel(e.getKey());
                    inflight.remove(e.getKey());
                    DcgNetwork.sendToServer(new DcgMessages.TaskDecline(e.getKey(), e.getValue().lease(),
                            DcgMessages.TaskDecline.LOW_FPS));
                }
            }
        }
        IpcProtocol.Status w = workerStatus;
        DcgNetwork.sendToServer(new DcgMessages.WorkerStatus(accepting, idle, w.running(), w.queued(), w.chunksPerSec(),
                fps, w.threads(), w.maxJobs(), w.benchB1(), w.benchPregen()));
    }

    private Component startupProgressMessage() {
        return switch (state) {
            case WAIT_BUNDLE -> Component.translatable("message.dcg.worker.progress.bundle");
            case INSTALLING -> Component.translatable("message.dcg.worker.progress.installing");
            case STARTING -> Component.translatable("message.dcg.worker.progress.starting");
            case CONNECTING -> Component.translatable("message.dcg.worker.progress.connecting");
            case VERIFYING -> Component.translatable("message.dcg.worker.progress.verifying");
            default -> null;
        };
    }

    static int maxThreads() {
        int configured = DcgClientConfig.WORKER_MAX_THREADS.get();
        return configured > 0 ? configured : Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
    }

    public String statusLine() {
        return String.format("worker: %s %s running=%d queued=%d %.1f chunks/s inflight=%d",
                state, detail, workerStatus.running(), workerStatus.queued(), workerStatus.chunksPerSec(), inflight.size())
                + String.format(" bench B1=%.0f/s pregen=%.0f/s maxJobs=%d", workerStatus.benchB1(),
                workerStatus.benchPregen(), workerStatus.maxJobs());
    }

    void close() {
        closed = true;
        State was = state;
        state = State.OFF;
        downloads.clear();
        waitingForDownload.clear();
        WorkerClient c = client;
        client = null;
        if (c != null) {
            if (process != null) {
                c.shutdownWorker();
            }
            c.close();
        }
        Process p = process;
        process = null;
        if (p != null) {
            p.onExit().orTimeout(20, TimeUnit.SECONDS).exceptionally(e -> {
                p.destroy();
                p.onExit().orTimeout(5, TimeUnit.SECONDS).exceptionally(e2 -> {
                    p.destroyForcibly();
                    return p;
                });
                return p;
            });
        }
        if (was != State.OFF) {
            DcgMod.LOGGER.info("[DCG] worker stopped");
        }
    }

    /** Unused task kinds are fine: the worker validates them. */
    static boolean isPregen(int kind) {
        return kind == Task.KIND_PREGEN;
    }
}
