package io.github.usun3n.dcg.worker.ipc;

import io.github.usun3n.dcg.DcgMod;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The controlling side of a worker IPC link (spec §3.3.1). Used by the game client and by the
 * server test harness. Callbacks run on the IPC reader thread.
 */
public final class WorkerClient implements AutoCloseable {
    public interface Listener {
        void onReady(Map<String, String> fingerprint);

        void onStatus(IpcProtocol.Status status);

        void onResult(IpcProtocol.Result result);

        void onClosed(String reason);
    }

    private final IpcConnection connection;
    private final ScheduledExecutorService heartbeat;

    private WorkerClient(IpcConnection connection) {
        this.connection = connection;
        this.heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dcg-worker-heartbeat");
            t.setDaemon(true);
            return t;
        });
    }

    public static WorkerClient connect(String host, int port, String token, Listener listener) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        WorkerClient c = new WorkerClient(new IpcConnection(socket));
        c.connection.start("dcg-worker-ipc", new IpcConnection.Handler() {
            @Override
            public void onFrame(int type, DataInputStream body) throws IOException {
                switch (type) {
                    case IpcProtocol.READY -> listener.onReady(IpcProtocol.readFingerprint(body));
                    case IpcProtocol.STATUS -> listener.onStatus(IpcProtocol.Status.read(body));
                    case IpcProtocol.RESULT -> listener.onResult(IpcProtocol.Result.read(body));
                    case IpcProtocol.ERROR -> DcgMod.LOGGER.warn("[DCG] worker error: {}", body.readUTF());
                    case IpcProtocol.HEARTBEAT -> {
                    }
                    default -> throw new IOException("unexpected IPC message " + type);
                }
            }

            @Override
            public void onClosed(Throwable cause) {
                c.heartbeat.shutdownNow();
                listener.onClosed(cause == null ? "closed" : cause.toString());
            }
        });
        c.connection.send(IpcProtocol.HELLO, o -> {
            o.writeInt(IpcProtocol.VERSION);
            o.writeUTF(token);
        });
        c.heartbeat.scheduleAtFixedRate(() -> c.connection.trySend(IpcProtocol.HEARTBEAT, o -> {
        }, e -> {
        }), 2, 2, TimeUnit.SECONDS);
        return c;
    }

    public boolean connected() {
        return !connection.isClosed();
    }

    public void assign(IpcProtocol.Task task) throws IOException {
        connection.send(IpcProtocol.ASSIGN, task::write);
    }

    public void cancel(long taskId) {
        connection.trySend(IpcProtocol.CANCEL, o -> o.writeLong(taskId), e -> {
        });
    }

    public void shutdownWorker() {
        connection.trySend(IpcProtocol.SHUTDOWN, o -> {
        }, e -> {
        });
    }

    @Override
    public void close() {
        heartbeat.shutdownNow();
        connection.close();
    }
}
