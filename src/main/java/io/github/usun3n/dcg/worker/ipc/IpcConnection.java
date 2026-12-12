package io.github.usun3n.dcg.worker.ipc;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.util.function.Consumer;

/**
 * One localhost IPC link between a client (or the server debug harness) and a worker
 * (spec §3.3.1). Frames: {@code u32 length, u8 type, body}. Writes are synchronized; reads happen on
 * a dedicated daemon thread that hands each frame to the handler.
 */
public final class IpcConnection implements Closeable {
    public static final int MAX_FRAME = 64 * 1024 * 1024;

    public interface Handler {
        void onFrame(int type, DataInputStream body) throws IOException;

        void onClosed(Throwable cause);
    }

    private final Socket socket;
    private final DataOutputStream out;
    private final DataInputStream in;
    private volatile boolean closed;

    public IpcConnection(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(30_000);
        this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 64 * 1024));
        this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
    }

    /** Start the reader thread. */
    public void start(String name, Handler handler) {
        Thread t = new Thread(() -> {
            Throwable cause = null;
            try {
                while (!closed) {
                    int len = in.readInt();
                    if (len < 1 || len > MAX_FRAME) {
                        throw new IOException("bad IPC frame length " + len);
                    }
                    int type = in.readUnsignedByte();
                    byte[] body = new byte[len - 1];
                    in.readFully(body);
                    handler.onFrame(type, new DataInputStream(new ByteArrayInputStream(body)));
                }
            } catch (EOFException e) {
                // peer closed
            } catch (Throwable e) {
                if (!closed) {
                    cause = e;
                }
            } finally {
                closeQuietly();
                handler.onClosed(cause);
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    public interface BodyWriter {
        void write(DataOutputStream body) throws IOException;
    }

    public void send(int type, BodyWriter writer) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        try (DataOutputStream body = new DataOutputStream(bytes)) {
            writer.write(body);
        }
        if (bytes.size() + 1 > MAX_FRAME) {
            throw new IOException("IPC frame too large: " + bytes.size());
        }
        synchronized (out) {
            try {
                out.writeInt(bytes.size() + 1);
                out.writeByte(type);
                bytes.writeTo(out);
                out.flush();
            } catch (IOException e) {
                closeQuietly();
                throw e;
            }
        }
    }

    /** Send, swallowing I/O errors (connection is closed on failure). */
    public boolean trySend(int type, BodyWriter writer, Consumer<IOException> onError) {
        try {
            send(type, writer);
            return true;
        } catch (IOException e) {
            onError.accept(e);
            closeQuietly();
            return false;
        }
    }

    public boolean isClosed() {
        return closed;
    }

    private void closeQuietly() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing
        }
    }

    @Override
    public void close() {
        closeQuietly();
    }

    // ---------------------------------------------------------------- helpers

    public static void writeLongs(DataOutputStream o, long[] a) throws IOException {
        o.writeInt(a.length);
        for (long v : a) {
            o.writeLong(v);
        }
    }

    public static long[] readLongs(DataInputStream i, int max) throws IOException {
        int n = i.readInt();
        if (n < 0 || n > max) {
            throw new IOException("array too long: " + n);
        }
        long[] a = new long[n];
        for (int k = 0; k < n; k++) {
            a[k] = i.readLong();
        }
        return a;
    }

    public static void writeBytes(DataOutputStream o, byte[] a) throws IOException {
        o.writeInt(a.length);
        o.write(a);
    }

    public static byte[] readBytes(DataInputStream i, int max) throws IOException {
        int n = i.readInt();
        if (n < 0 || n > max) {
            throw new IOException("byte array too long: " + n);
        }
        byte[] a = new byte[n];
        i.readFully(a);
        return a;
    }
}
