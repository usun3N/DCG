package io.github.usun3n.dcm.worker.ipc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Message types and bodies of the client ⇔ worker IPC (spec §3.3.1).
 */
public final class IpcProtocol {
    public static final int VERSION = 1;

    /** client → worker: {@code int version, utf token} */
    public static final int HELLO = 1;
    /** worker → client: {@code utf fingerprint overall, int n, n × (utf name, utf hash)} */
    public static final int READY = 2;
    /** client → worker: {@link Task} */
    public static final int ASSIGN = 3;
    /** worker → client: {@link Result} */
    public static final int RESULT = 4;
    /** client → worker: {@code long taskId} */
    public static final int CANCEL = 5;
    /** worker → client: {@code int running, int queued, float chunksPerSec, int heapMb, int threads} */
    public static final int STATUS = 6;
    /** both directions, empty */
    public static final int HEARTBEAT = 7;
    /** client → worker: empty; worker stops */
    public static final int SHUTDOWN = 8;
    /** worker → client: {@code utf message}; then closes */
    public static final int ERROR = 9;

    private IpcProtocol() {
    }

    /**
     * A generation task as seen by the worker.
     *
     * @param outputs        chunks whose final state is returned
     * @param decorateOrder  for pregen: interior chunks to take to FEATURES, in this order; empty for B1
     * @param targetStatus   B1: carvers; pregen: features
     * @param inputs         {@link io.github.usun3n.dcm.task.ChunkBatch} with the server state of all outputs
     */
    public record Task(long taskId, int kind, String dimension, String targetStatus, long[] outputs,
                       long[] decorateOrder, byte[] inputs) {
        public void write(DataOutputStream o) throws IOException {
            o.writeLong(taskId);
            o.writeInt(kind);
            o.writeUTF(dimension);
            o.writeUTF(targetStatus);
            IpcConnection.writeLongs(o, outputs);
            IpcConnection.writeLongs(o, decorateOrder);
            IpcConnection.writeBytes(o, inputs);
        }

        public static Task read(DataInputStream i) throws IOException {
            return new Task(i.readLong(), i.readInt(), i.readUTF(), i.readUTF(), IpcConnection.readLongs(i, 4096),
                    IpcConnection.readLongs(i, 4096), IpcConnection.readBytes(i, IpcConnection.MAX_FRAME));
        }
    }

    /** @param chunks {@link io.github.usun3n.dcm.task.ChunkBatch} of all outputs (only if ok) */
    public record Result(long taskId, boolean ok, String error, long millis, byte[] chunks) {
        public void write(DataOutputStream o) throws IOException {
            o.writeLong(taskId);
            o.writeBoolean(ok);
            o.writeUTF(error == null ? "" : error);
            o.writeLong(millis);
            IpcConnection.writeBytes(o, chunks);
        }

        public static Result read(DataInputStream i) throws IOException {
            return new Result(i.readLong(), i.readBoolean(), i.readUTF(), i.readLong(),
                    IpcConnection.readBytes(i, IpcConnection.MAX_FRAME));
        }
    }

    public static void writeFingerprint(DataOutputStream o, String overall, Map<String, String> components) throws IOException {
        o.writeUTF(overall);
        o.writeInt(components.size());
        for (Map.Entry<String, String> e : components.entrySet()) {
            o.writeUTF(e.getKey());
            o.writeUTF(e.getValue());
        }
    }

    public static Map<String, String> readFingerprint(DataInputStream i) throws IOException {
        i.readUTF(); // overall, recomputed by the receiver
        int n = i.readInt();
        if (n < 0 || n > 4096) {
            throw new IOException("bad fingerprint size " + n);
        }
        Map<String, String> m = new LinkedHashMap<>();
        for (int k = 0; k < n; k++) {
            m.put(i.readUTF(), i.readUTF());
        }
        return m;
    }
}
