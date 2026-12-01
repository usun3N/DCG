package io.github.usun3n.dcg.server;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.fingerprint.Fingerprint;
import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.task.Task;
import io.github.usun3n.dcg.task.WorkerLink;
import io.github.usun3n.dcg.worker.ipc.IpcProtocol;
import io.github.usun3n.dcg.worker.ipc.WorkerClient;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test harness (spec §10.2): the server drives a worker directly over IPC, without a game client.
 * Started with {@code /dcg debug worker attach <port> <token>}. The worker is always treated as idle.
 */
public final class LocalWorkerLink implements WorkerLink {
    private final DcgServer dcg;
    private final UUID id = UUID.randomUUID();
    private final String name;
    private final Map<Long, Long> leases = new ConcurrentHashMap<>();
    private volatile WorkerClient client;

    private LocalWorkerLink(DcgServer dcg, String name) {
        this.dcg = dcg;
        this.name = name;
    }

    public static LocalWorkerLink attach(DcgServer dcg, String host, int port, String token) throws IOException {
        LocalWorkerLink link = new LocalWorkerLink(dcg, "harness@" + port);
        // Registered on the server thread before READY can arrive (READY is handled via server.execute).
        dcg.tasks().addWorker(link);
        try {
            link.client = connectClient(dcg, link, host, port, token);
        } catch (IOException e) {
            dcg.tasks().removeWorker(link.id);
            throw e;
        }
        return link;
    }

    private static WorkerClient connectClient(DcgServer dcg, LocalWorkerLink link, String host, int port, String token)
            throws IOException {
        return WorkerClient.connect(host, port, token, new WorkerClient.Listener() {
            @Override
            public void onReady(Map<String, String> fingerprint) {
                dcg.server().execute(() -> {
                    // A harness worker is started by hand, not from the worldgen bundle: compare everything else.
                    Map<String, String> server = new java.util.TreeMap<>(dcg.fingerprint());
                    Map<String, String> worker = new java.util.TreeMap<>(fingerprint);
                    server.remove("bundle");
                    worker.remove("bundle");
                    List<String> diff = Fingerprint.mismatches(server, worker, dcg.relevantMods());
                    dcg.tasks().setVerdict(link.id, diff.isEmpty(), diff.isEmpty() ? "match" : "mismatch " + diff);
                    DcgMod.LOGGER.info("[DCG] harness worker {} fingerprint: {}", link.name, diff.isEmpty() ? "match" : diff);
                });
            }

            @Override
            public void onStatus(IpcProtocol.Status st) {
                DcgMessages.WorkerStatus s = new DcgMessages.WorkerStatus(true, true, st.running(), st.queued(),
                        st.chunksPerSec(), 0, st.threads(), st.maxJobs(), st.benchB1(), st.benchPregen());
                dcg.server().execute(() -> dcg.tasks().onStatus(link.id, s));
            }

            @Override
            public void onResult(IpcProtocol.Result result) {
                Long lease = link.leases.remove(result.taskId());
                if (lease == null) {
                    return;
                }
                dcg.server().execute(() -> {
                    if (result.ok()) {
                        dcg.tasks().onResult(link.id, result.taskId(), lease, result.chunks());
                    } else {
                        DcgMod.LOGGER.warn("[DCG] harness task {} failed: {}", result.taskId(), result.error());
                        dcg.tasks().onDecline(link.id, result.taskId(), lease, DcgMessages.TaskDecline.INTERNAL_ERROR);
                    }
                });
            }

            @Override
            public void onClosed(String reason) {
                DcgMod.LOGGER.info("[DCG] harness worker {} disconnected: {}", link.name, reason);
                dcg.server().execute(() -> dcg.tasks().removeWorker(link.id));
            }
        });
    }

    @Override
    public UUID id() {
        return id;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean connected() {
        WorkerClient c = client;
        return c != null && c.connected();
    }

    @Override
    public void assign(Task task, Task.Assignment a, byte[] inputs) {
        leases.put(task.id(), a.lease());
        try {
            client.assign(new IpcProtocol.Task(task.id(), task.kind(), task.dimension().location().toString(),
                    task.targetStatus(), task.outputs(), task.decorateOrder(), inputs));
        } catch (IOException e) {
            leases.remove(task.id());
            DcgMod.LOGGER.warn("[DCG] harness assign failed", e);
        }
    }

    @Override
    public void revoke(long[] taskIds) {
        for (long id : taskIds) {
            leases.remove(id);
            client.cancel(id);
        }
    }

    public void detach() {
        client.close();
    }
}
