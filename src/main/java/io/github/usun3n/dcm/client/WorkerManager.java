package io.github.usun3n.dcm.client;

import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.cache.Digest128;
import io.github.usun3n.dcm.config.DcmClientConfig;
import io.github.usun3n.dcm.net.DcmMessages;
import io.github.usun3n.dcm.net.DcmNetwork;
import io.github.usun3n.dcm.task.Task;
import io.github.usun3n.dcm.worker.ipc.IpcProtocol;
import io.github.usun3n.dcm.worker.ipc.WorkerClient;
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

    private final Minecraft mc = Minecraft.getInstance();
    private final WorkerInstaller installer;
    private final DcmMessages.Hello hello;
    private volatile State state = State.OFF;
    private String detail = "";

    private ByteArrayOutputStream bundleBuf;
    private int bundleNext;
    private Path bundlePath;

    private volatile WorkerClient client;
    private Process process;

    private record Inflight(long lease, boolean urgent) {
    }

    private final Map<Long, Inflight> inflight = new ConcurrentHashMap<>();
    private final Map<Long, byte[][]> downloads = new HashMap<>();
    private final Map<Long, DcmMessages.Assign> waitingForDownload = new HashMap<>();

    private volatile IpcProtocol.Status workerStatus = new IpcProtocol.Status(0, 0, 0f, 0, 0, 1, 0f, 0f);
    private long lastUrgentMs = System.currentTimeMillis();
    private long lastInputMs = System.currentTimeMillis();
    private int tick;
    private long nextUploadId = System.nanoTime();
    private final BatteryMonitor battery = new BatteryMonitor();

    WorkerManager(DcmMessages.Hello hello) {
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
        DcmMod.LOGGER.info("[DCM] worker: {} {}", s, d);
    }

    // ------------------------------------------------------------------ bring-up

    void begin() {
        String external = DcmClientConfig.WORKER_EXTERNAL_ADDRESS.get().trim();
        if (!external.isEmpty()) {
            int colon = external.lastIndexOf(':');
            String host = colon < 0 ? "127.0.0.1" : external.substring(0, colon);
            int port = Integer.parseInt(external.substring(colon + 1));
            connect(host, port, DcmClientConfig.WORKER_EXTERNAL_TOKEN.get());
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
            DcmNetwork.sendToServer(new DcmMessages.BundleRequest(hello.bundleHash()));
        }
    }

    void onBundleChunk(DcmMessages.BundleChunk m) {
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
        if (!io.github.usun3n.dcm.fingerprint.Fingerprint.sha(data).equals(expect)) {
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
        int memory = DcmClientConfig.WORKER_MEMORY_MB.get();
        int threads = maxThreads();
        boolean keep = DcmClientConfig.WORKER_KEEP_WORLD.get();
        String hex = HexFormat.of().formatHex(hello.bundleHash());
        UUID worldId = hello.worldId();
        Thread t = new Thread(() -> {
            try {
                if (!installer.installed()) {
                    mc.execute(() -> set(State.INSTALLING, "first run: installing the worker server"));
                    installer.install(msg -> mc.execute(() -> detail = msg));
                }
                mc.execute(() -> set(State.STARTING, ""));
                WorkerInstaller.Launched l = installer.launch(worldId, bundlePath, hex, serverMods, memory, threads, keep);
                process = l.process();
                int port = l.port().get(5, TimeUnit.MINUTES);
                mc.execute(() -> connect("127.0.0.1", port, l.token()));
            } catch (Exception e) {
                DcmMod.LOGGER.error("[DCM] worker start failed", e);
                mc.execute(() -> {
                    set(State.FAILED, e.getMessage() == null ? e.toString() : e.getMessage());
                    if (mc.player != null) {
                        mc.player.displayClientMessage(Component.literal("[DCM] worker unavailable: " + detail), false);
                    }
                });
            }
        }, "dcm-worker-launch");
        t.setDaemon(true);
        t.start();
    }

    private void connect(String host, int port, String token) {
        set(State.CONNECTING, host + ":" + port);
        try {
            client = WorkerClient.connect(host, port, token, new WorkerClient.Listener() {
                @Override
                public void onReady(Map<String, String> ready) {
                    Map<String, String> fp = new java.util.LinkedHashMap<>(ready);
                    if (!DcmClientConfig.WORKER_EXTERNAL_ADDRESS.get().trim().isEmpty()) {
                        // Development: an external worker was not started from this server's bundle.
                        DcmMod.LOGGER.warn("[DCM] external worker: assuming it matches the server's worldgen bundle");
                        fp.put("bundle", HexFormat.of().formatHex(hello.bundleHash()));
                    }
                    String[] names = fp.keySet().toArray(new String[0]);
                    String[] hashes = new String[names.length];
                    for (int i = 0; i < names.length; i++) {
                        hashes[i] = fp.get(names[i]);
                    }
                    mc.execute(() -> {
                        set(State.VERIFYING, "");
                        DcmNetwork.sendToServer(new DcmMessages.FingerprintReport(names, hashes));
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
                            declineAll(DcmMessages.TaskDecline.WORKER_DOWN);
                        }
                    });
                }
            });
        } catch (IOException e) {
            set(State.FAILED, "cannot connect to worker: " + e.getMessage());
        }
    }

    void onVerdict(DcmMessages.FingerprintVerdict m) {
        if (m.accepted()) {
            set(State.ACCEPTED, "");
        } else {
            set(State.REJECTED, m.detail());
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.literal(
                        "[DCM] your worldgen environment differs from the server (" + m.detail() + "); no generation tasks"), false);
            }
        }
    }

    // ------------------------------------------------------------------ relay

    void onAssign(DcmMessages.Assign m) {
        if (m.downloadId() != 0) {
            byte[][] parts = downloads.remove(m.downloadId());
            if (parts == null) {
                waitingForDownload.put(m.downloadId(), m);
                return;
            }
            forward(m, join(parts));
            return;
        }
        forward(m, m.inlineInputs());
    }

    void onDownloadFragment(DcmMessages.DownloadFragment m) {
        if (m.total() <= 0 || m.total() > 1024 || m.index() < 0 || m.index() >= m.total()) {
            return;
        }
        byte[][] parts = downloads.computeIfAbsent(m.downloadId(), k -> new byte[m.total()][]);
        if (parts.length != m.total()) {
            downloads.remove(m.downloadId());
            return;
        }
        parts[m.index()] = m.data();
        for (byte[] p : parts) {
            if (p == null) {
                return;
            }
        }
        DcmMessages.Assign waiting = waitingForDownload.remove(m.downloadId());
        if (waiting != null) {
            downloads.remove(m.downloadId());
            forward(waiting, join(parts));
        }
    }

    private static byte[] join(byte[][] parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private void forward(DcmMessages.Assign m, byte[] inputs) {
        WorkerClient c = client;
        if (state != State.ACCEPTED || c == null || !c.connected()) {
            DcmNetwork.sendToServer(new DcmMessages.TaskDecline(m.taskId(), m.lease(), DcmMessages.TaskDecline.WORKER_DOWN));
            return;
        }
        if (m.urgent()) {
            lastUrgentMs = System.currentTimeMillis();
            // Urgent work preempts pregen immediately (spec §6A.4).
            for (Map.Entry<Long, Inflight> e : new ArrayList<>(inflight.entrySet())) {
                if (!e.getValue().urgent()) {
                    c.cancel(e.getKey());
                    inflight.remove(e.getKey());
                    DcmNetwork.sendToServer(new DcmMessages.TaskDecline(e.getKey(), e.getValue().lease(),
                            DcmMessages.TaskDecline.PREEMPTED));
                }
            }
        }
        inflight.put(m.taskId(), new Inflight(m.lease(), m.urgent()));
        try {
            c.assign(new IpcProtocol.Task(m.taskId(), m.kind(), m.dimension().toString(), m.targetStatus(),
                    m.outputs(), m.decorateOrder(), inputs));
        } catch (IOException e) {
            inflight.remove(m.taskId());
            DcmNetwork.sendToServer(new DcmMessages.TaskDecline(m.taskId(), m.lease(), DcmMessages.TaskDecline.WORKER_DOWN));
        }
    }

    void onRevoke(DcmMessages.LeaseRevoke m) {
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
            DcmMod.LOGGER.warn("[DCM] worker task {} failed: {}", r.taskId(), r.error());
            DcmNetwork.sendToServer(new DcmMessages.TaskDecline(r.taskId(), f.lease(), DcmMessages.TaskDecline.INTERNAL_ERROR));
            return;
        }
        byte[] data = r.chunks();
        long uploadId = nextUploadId++;
        int size = DcmNetwork.UPLOAD_FRAGMENT_BYTES;
        int total = Math.max(1, (data.length + size - 1) / size);
        for (int i = 0; i < total; i++) {
            DcmNetwork.sendToServer(new DcmMessages.UploadFragment(uploadId, i, total,
                    java.util.Arrays.copyOfRange(data, i * size, Math.min(data.length, (i + 1) * size))));
        }
        Digest128 d = Digest128.of(data);
        DcmNetwork.sendToServer(new DcmMessages.UploadComplete(uploadId, r.taskId(), f.lease(), d.hi(), d.lo()));
    }

    private void declineAll(int reason) {
        for (Map.Entry<Long, Inflight> e : new ArrayList<>(inflight.entrySet())) {
            DcmNetwork.sendToServer(new DcmMessages.TaskDecline(e.getKey(), e.getValue().lease(), reason));
        }
        inflight.clear();
    }

    // ------------------------------------------------------------------ status (§6A.6)

    void noteInput() {
        lastInputMs = System.currentTimeMillis();
    }

    void tick() {
        if (++tick % 40 != 0 || state != State.ACCEPTED) {
            return;
        }
        int fps = mc.getFps();
        int floor = DcmClientConfig.WORKER_FPS_FLOOR.get();
        long now = System.currentTimeMillis();
        boolean accepting = fps >= floor || mc.isPaused();
        boolean idle = accepting
                && now - lastUrgentMs > DcmClientConfig.PREGEN_IDLE_DELAY_SEC.get() * 1000L
                && (fps >= floor + 10 || mc.isPaused())
                && (DcmClientConfig.PREGEN_ON_BATTERY.get() || !battery.onBattery());
        if (!accepting) {
            // Below the FPS floor: hand back what is not started yet (spec §8).
            WorkerClient c = client;
            for (Map.Entry<Long, Inflight> e : new ArrayList<>(inflight.entrySet())) {
                if (!e.getValue().urgent() && c != null) {
                    c.cancel(e.getKey());
                    inflight.remove(e.getKey());
                    DcmNetwork.sendToServer(new DcmMessages.TaskDecline(e.getKey(), e.getValue().lease(),
                            DcmMessages.TaskDecline.LOW_FPS));
                }
            }
        }
        IpcProtocol.Status w = workerStatus;
        DcmNetwork.sendToServer(new DcmMessages.WorkerStatus(accepting, idle, w.running(), w.queued(), w.chunksPerSec(),
                fps, w.threads(), w.maxJobs(), w.benchB1(), w.benchPregen()));
    }

    static int maxThreads() {
        int configured = DcmClientConfig.WORKER_MAX_THREADS.get();
        return configured > 0 ? configured : Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
    }

    public String statusLine() {
        return String.format("worker: %s %s running=%d queued=%d %.1f chunks/s inflight=%d",
                state, detail, workerStatus.running(), workerStatus.queued(), workerStatus.chunksPerSec(), inflight.size())
                + String.format(" bench B1=%.0f/s pregen=%.0f/s maxJobs=%d", workerStatus.benchB1(),
                workerStatus.benchPregen(), workerStatus.maxJobs());
    }

    void close() {
        State was = state;
        state = State.OFF;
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
                return p;
            });
        }
        if (was != State.OFF) {
            DcmMod.LOGGER.info("[DCM] worker stopped");
        }
    }

    /** Unused task kinds are fine: the worker validates them. */
    static boolean isPregen(int kind) {
        return kind == Task.KIND_PREGEN;
    }
}
