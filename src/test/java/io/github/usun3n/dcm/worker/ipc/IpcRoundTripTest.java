package io.github.usun3n.dcm.worker.ipc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** WorkerClient against a fake worker speaking the IPC protocol over a real loopback socket. */
class IpcRoundTripTest {

    @Test
    void helloReadyAssignResultCancel() throws Exception {
        CompletableFuture<Map<String, String>> ready = new CompletableFuture<>();
        CompletableFuture<IpcProtocol.Result> result = new CompletableFuture<>();
        CompletableFuture<Long> cancelled = new CompletableFuture<>();
        CompletableFuture<String> tokenSeen = new CompletableFuture<>();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread fake = new Thread(() -> {
                try {
                    Socket s = server.accept();
                    IpcConnection c = new IpcConnection(s);
                    c.start("fake-worker", new IpcConnection.Handler() {
                        @Override
                        public void onFrame(int type, DataInputStream body) throws IOException {
                            switch (type) {
                                case IpcProtocol.HELLO -> {
                                    assertEquals(IpcProtocol.VERSION, body.readInt());
                                    tokenSeen.complete(body.readUTF());
                                    c.send(IpcProtocol.READY, o -> IpcProtocol.writeFingerprint(o, "all", Map.of("seed", "abc")));
                                }
                                case IpcProtocol.ASSIGN -> {
                                    IpcProtocol.Task t = IpcProtocol.Task.read(body);
                                    c.send(IpcProtocol.RESULT, o -> new IpcProtocol.Result(t.taskId(), true, "", 12,
                                            t.inputs()).write(o));
                                }
                                case IpcProtocol.CANCEL -> cancelled.complete(body.readLong());
                                default -> {
                                }
                            }
                        }

                        @Override
                        public void onClosed(Throwable cause) {
                        }
                    });
                } catch (IOException e) {
                    ready.completeExceptionally(e);
                }
            });
            fake.setDaemon(true);
            fake.start();

            WorkerClient client = WorkerClient.connect("127.0.0.1", server.getLocalPort(), "secret", new WorkerClient.Listener() {
                @Override
                public void onReady(Map<String, String> fingerprint) {
                    ready.complete(fingerprint);
                }

                @Override
                public void onStatus(int running, int queued, float chunksPerSec, int heapMb, int threads) {
                }

                @Override
                public void onResult(IpcProtocol.Result r) {
                    result.complete(r);
                }

                @Override
                public void onClosed(String reason) {
                }
            });
            assertEquals("secret", tokenSeen.get(5, TimeUnit.SECONDS));
            assertEquals(Map.of("seed", "abc"), ready.get(5, TimeUnit.SECONDS));

            byte[] payload = new byte[200_000];
            payload[123] = 7;
            client.assign(new IpcProtocol.Task(99L, 1, "minecraft:overworld", "minecraft:features",
                    new long[] {1, 2, 3}, new long[] {2}, payload));
            IpcProtocol.Result r = result.get(5, TimeUnit.SECONDS);
            assertEquals(99L, r.taskId());
            assertTrue(r.ok());
            assertArrayEquals(payload, r.chunks());

            client.cancel(99L);
            assertEquals(99L, cancelled.get(5, TimeUnit.SECONDS));
            client.close();
        }
    }
}
