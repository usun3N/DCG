package io.github.usun3n.dcm.client;

/**
 * Client-side state of feature A for the current connection.
 * Set from the handshake (M1); 0 means "not connected to a DCM server".
 */
public final class ClientStreamState {
    private static volatile int streamDistance;

    private ClientStreamState() {
    }

    public static int streamDistance() {
        return streamDistance;
    }

    public static void setStreamDistance(int chunks) {
        streamDistance = Math.max(0, chunks);
    }

    public static void reset() {
        streamDistance = 0;
    }

    /**
     * Storage radius the ClientChunkCache needs so streamed chunks are not discarded
     * (vanilla keeps "server radius + 3", spec §4.3).
     */
    public static int requiredStorageRadius() {
        int d = streamDistance;
        return d <= 0 ? 0 : d + 3;
    }
}
