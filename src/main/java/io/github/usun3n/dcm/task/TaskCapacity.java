package io.github.usun3n.dcm.task;

import io.github.usun3n.dcm.net.DcmMessages;
import org.jetbrains.annotations.Nullable;

/**
 * How many urgent tasks a worker may hold (spec §5.2 step 4, revised in appendix C.9).
 *
 * <ol>
 *   <li>Start from ~2 s of work at the rate the worker measured at start-up (its benchmark), or at the
 *       live rate before the benchmark is in.</li>
 *   <li>If the worker has free slots and an empty queue, fill the free slots (the estimate was low).</li>
 *   <li>If the worker's queue is building up (≥ 2 waiting), hand out nothing more.</li>
 *   <li>Never more than it runs concurrently plus a queue of 2.</li>
 * </ol>
 */
public final class TaskCapacity {
    static final double HORIZON_SECONDS = 2.0;
    static final int EXTRA_QUEUE = 2;

    private TaskCapacity() {
    }

    public static int of(@Nullable DcmMessages.WorkerStatus s, int inflight, int chunksPerTask) {
        if (s == null) {
            return 1;
        }
        int maxJobs = Math.max(1, s.maxJobs());
        double rate = s.benchB1() > 0 ? s.benchB1() : Math.max(1.0, s.throughput());
        int cap = (int) Math.ceil(rate * HORIZON_SECONDS / Math.max(1, chunksPerTask));
        if (s.queued() == 0 && s.running() < maxJobs) {
            cap = Math.max(cap, inflight + (maxJobs - s.running()));
        }
        if (s.queued() >= 2) {
            cap = Math.min(cap, inflight);
        }
        return Math.max(1, Math.min(maxJobs + EXTRA_QUEUE, cap));
    }
}
