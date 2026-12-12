package io.github.usun3n.dcg.worker;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.DcgMode;
import io.github.usun3n.dcg.fingerprint.Fingerprint;
import io.github.usun3n.dcg.worker.ipc.IpcConnection;
import io.github.usun3n.dcg.worker.ipc.IpcProtocol;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.GameRules;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * The worker side (spec §3.3): a headless Forge dedicated server started with
 * {@code -Ddcg.mode=worker}. It accepts one controlling IPC connection on 127.0.0.1, authenticated by
 * {@code -Ddcg.token}, and runs generation tasks with {@link GenerationEngine}.
 *
 * <p>System properties: {@code dcg.port} (0 = pick), {@code dcg.token}, {@code dcg.parentPid}
 * (exit when that process dies), {@code dcg.bundleHash} (reported in the fingerprint),
 * {@code dcg.maxJobs}.
 */
public final class WorkerRuntime {
    /** Printed to stdout once listening, so a launcher can learn the port. */
    public static final String READY_LINE = "DCG-WORKER-LISTENING port=";

    private MinecraftServer server;
    private GenerationEngine engine;
    private WorkerBenchmark benchmark;
    private Map<String, String> fingerprint;
    private final Object connLock = new Object();
    private volatile IpcConnection connection;
    private ServerSocket listener;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dcg-worker-timer");
        t.setDaemon(true);
        return t;
    });
    private volatile long lastHeardNanos = System.nanoTime();

    @SubscribeEvent
    public void onStarted(ServerStartedEvent event) {
        if (DcgMode.current() != DcgMode.WORKER) {
            return;
        }
        server = event.getServer();
        GameRules rules = server.getGameRules();
        rules.getRule(GameRules.RULE_DAYLIGHT).set(false, server);
        rules.getRule(GameRules.RULE_WEATHER_CYCLE).set(false, server);
        rules.getRule(GameRules.RULE_DOMOBSPAWNING).set(false, server);
        rules.getRule(GameRules.RULE_RANDOMTICKING).set(0, server);
        rules.getRule(GameRules.RULE_DOFIRETICK).set(false, server);
        WorkerProcess.lowerOwnPriority();

        fingerprint = Fingerprint.compute(server, System.getProperty("dcg.bundleHash", ""));
        DcgMod.LOGGER.info("[DCG] worker fingerprint {}", Fingerprint.overall(fingerprint));
        // Enough concurrent tasks to keep every generation thread busy (a B1 tile is 16 chunks).
        engine = new GenerationEngine(server, Integer.getInteger("dcg.maxJobs", Math.max(4, threads() / 2)), this::sendResult);
        benchmark = new WorkerBenchmark(engine);
        benchmark.start();
        startListening();
        watchParent();
        timer.scheduleAtFixedRate(this::sendStatus, 2, 2, TimeUnit.SECONDS);
    }

    @SubscribeEvent
    public void onTick(TickEvent.ServerTickEvent event) {
        if (engine != null && event.phase == TickEvent.Phase.END) {
            engine.tick();
        }
    }

    @SubscribeEvent
    public void onStopping(ServerStoppingEvent event) {
        timer.shutdownNow();
        if (engine != null) {
            engine.shutdown();
        }
        IpcConnection c = connection;
        if (c != null) {
            c.close();
        }
        try {
            if (listener != null) {
                listener.close();
            }
        } catch (IOException ignored) {
            // stopping
        }
    }

    private void startListening() {
        String token = System.getProperty("dcg.token", "");
        if (token.isEmpty()) {
            DcgMod.LOGGER.error("[DCG] worker started without -Ddcg.token; refusing IPC connections");
        }
        try {
            // Explicit IPv4: Forge prefers IPv6, where getLoopbackAddress() is ::1 and 127.0.0.1 is refused.
            listener = new ServerSocket(Integer.getInteger("dcg.port", 0), 1, InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
            DcgMod.LOGGER.error("[DCG] worker could not listen", e);
            server.halt(false);
            return;
        }
        System.out.println(READY_LINE + listener.getLocalPort());
        System.out.flush();
        DcgMod.LOGGER.info("[DCG] worker listening on 127.0.0.1:{}", listener.getLocalPort());
        Thread t = new Thread(() -> {
            while (!listener.isClosed()) {
                try {
                    Socket s = listener.accept();
                    accept(s, token);
                } catch (IOException e) {
                    if (!listener.isClosed()) {
                        DcgMod.LOGGER.warn("[DCG] worker accept failed", e);
                    }
                }
            }
        }, "dcg-worker-accept");
        t.setDaemon(true);
        t.start();
    }

    private void accept(Socket socket, String token) throws IOException {
        IpcConnection c = new IpcConnection(socket);
        final boolean[] authed = {false};
        c.start("dcg-worker-ipc", new IpcConnection.Handler() {
            @Override
            public void onFrame(int type, DataInputStream body) throws IOException {
                if (!authed[0]) {
                    if (type != IpcProtocol.HELLO || body.readInt() != IpcProtocol.VERSION || token.isEmpty()
                            || !token.equals(body.readUTF())) {
                        c.trySend(IpcProtocol.ERROR, o -> o.writeUTF("unauthorized"), e -> {
                        });
                        throw new IOException("unauthorized IPC client");
                    }
                    authed[0] = true;
                    lastHeardNanos = System.nanoTime();
                    IpcConnection old;
                    synchronized (connLock) {
                        old = connection;
                        connection = c;
                    }
                    if (old != null) {
                        old.close();
                    }
                    c.send(IpcProtocol.READY, o -> IpcProtocol.writeFingerprint(o, Fingerprint.overall(fingerprint), fingerprint));
                    return;
                }
                lastHeardNanos = System.nanoTime();
                switch (type) {
                    case IpcProtocol.ASSIGN -> engine.submit(IpcProtocol.Task.read(body));
                    case IpcProtocol.CANCEL -> engine.cancel(body.readLong());
                    case IpcProtocol.HEARTBEAT -> {
                    }
                    case IpcProtocol.SHUTDOWN -> server.execute(() -> server.halt(false));
                    default -> throw new IOException("unexpected IPC message " + type);
                }
            }

            @Override
            public void onClosed(Throwable cause) {
                boolean wasActive;
                synchronized (connLock) {
                    wasActive = connection == c;
                    if (wasActive) {
                        connection = null;
                    }
                }
                if (wasActive) {
                    if (engine != null) {
                        engine.cancelAll();
                    }
                    DcgMod.LOGGER.info("[DCG] controller disconnected{}", cause == null ? "" : ": " + cause);
                }
            }
        });
    }

    private void sendResult(IpcProtocol.Result r) {
        if (r.taskId() < 0) {
            benchmark.onResult(r); // internal benchmark task
            return;
        }
        IpcConnection c = connection;
        if (c != null) {
            c.trySend(IpcProtocol.RESULT, r::write, e -> DcgMod.LOGGER.warn("[DCG] could not send result", e));
        }
    }

    private void sendStatus() {
        IpcConnection c = connection;
        GenerationEngine e = engine;
        if (c == null || e == null) {
            return;
        }
        Runtime rt = Runtime.getRuntime();
        int heapMb = (int) ((rt.totalMemory() - rt.freeMemory()) >> 20);
        IpcProtocol.Status s = new IpcProtocol.Status(e.running(), e.queued(), e.throughput(), heapMb, threads(),
                e.maxConcurrent(), benchmark.b1(), benchmark.pregen());
        c.trySend(IpcProtocol.STATUS, s::write, err -> {
        });
    }

    static int threads() {
        return Integer.getInteger("max.bg.threads", Math.max(1, Runtime.getRuntime().availableProcessors() - 1));
    }

    /** Exit when the launching client process dies, or when nobody talked to us for a long time. */
    private void watchParent() {
        long pid = Long.getLong("dcg.parentPid", -1L);
        if (pid > 0) {
            ProcessHandle.of(pid).ifPresentOrElse(
                    h -> h.onExit().thenRun(() -> {
                        DcgMod.LOGGER.info("[DCG] parent process {} exited; stopping worker", pid);
                        server.execute(() -> server.halt(false));
                    }),
                    () -> server.execute(() -> server.halt(false)));
        }
        long idleLimit = Long.getLong("dcg.idleExitMs", pid > 0 ? 120_000L : -1L);
        if (idleLimit > 0) {
            timer.scheduleAtFixedRate(() -> {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastHeardNanos);
                if (connection == null && elapsedMs > idleLimit) {
                    DcgMod.LOGGER.info("[DCG] no controller for {} ms; stopping worker", idleLimit);
                    server.execute(() -> server.halt(false));
                }
            }, 10, 10, TimeUnit.SECONDS);
        }
    }
}
