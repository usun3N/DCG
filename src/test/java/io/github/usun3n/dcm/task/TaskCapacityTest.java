package io.github.usun3n.dcm.task;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.usun3n.dcm.net.DcmMessages.WorkerStatus;
import org.junit.jupiter.api.Test;

class TaskCapacityTest {
    private static WorkerStatus status(int running, int queued, float tput, int maxJobs, float benchB1) {
        return new WorkerStatus(true, false, running, queued, tput, 120, 27, maxJobs, benchB1, 0f);
    }

    @Test
    void unknownWorkerGetsOne() {
        assertEquals(1, TaskCapacity.of(null, 0, 16));
    }

    @Test
    void benchmarkSetsTheStartingAmount() {
        // 80 chunks/s measured, 16-chunk tiles, 2 s of work → 10 tasks (queue non-empty: no slot filling)
        assertEquals(10, TaskCapacity.of(status(13, 1, 0f, 13, 80f), 0, 16));
        // capped at maxJobs + 2
        assertEquals(6, TaskCapacity.of(status(0, 1, 0f, 4, 80f), 0, 16));
        // an idle worker gets all its slots even if the benchmark suggests fewer
        assertEquals(13, TaskCapacity.of(status(0, 0, 0f, 13, 80f), 0, 16));
    }

    @Test
    void lowLiveThroughputDoesNotStarveAnIdleWorker() {
        // The old rule (2 s at the live rate) gave ceil(15*2/16)=2 tasks to a 13-job worker.
        assertEquals(13, TaskCapacity.of(status(0, 0, 15f, 13, 0f), 0, 16));
        // Partly busy, empty queue: fill the free slots.
        assertEquals(8 + 5, TaskCapacity.of(status(8, 0, 15f, 13, 0f), 8, 16));
    }

    @Test
    void backlogHoldsBack() {
        assertEquals(10, TaskCapacity.of(status(13, 3, 40f, 13, 80f), 10, 16));
        assertEquals(1, TaskCapacity.of(status(1, 2, 5f, 13, 0f), 0, 16));
    }
}
