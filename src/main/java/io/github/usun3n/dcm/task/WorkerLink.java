package io.github.usun3n.dcm.task;

import java.util.UUID;

/**
 * How the server talks to one worker: through a player's client (normal case) or directly over
 * IPC (the server-side test harness, {@code /dcm debug worker attach}).
 */
public interface WorkerLink {
    UUID id();

    String name();

    boolean connected();

    /** Send a task; {@code inputs} is the encoded {@link ChunkBatch}. */
    void assign(Task task, Task.Assignment assignment, byte[] inputs);

    void revoke(long[] taskIds);
}
