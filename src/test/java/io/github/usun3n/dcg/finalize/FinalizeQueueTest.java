package io.github.usun3n.dcg.finalize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class FinalizeQueueTest {
    private static final UUID EXPLORER = new UUID(0, 1);
    private static final UUID BUILDER = new UUID(0, 2);

    @Test
    void ordersByClassThenDistance() {
        FinalizeQueue<String> q = new FinalizeQueue<>(0.5);
        q.add("lookahead", FinalizeQueue.LOOKAHEAD, 1, null);
        q.add("stream-far", FinalizeQueue.STREAM, 900, null);
        q.add("stream-near", FinalizeQueue.STREAM, 100, null);
        q.add("slow", FinalizeQueue.SLOW_PLAYER_SIM, 5000, null);
        q.add("fast", FinalizeQueue.FAST_PLAYER_SIM, 0, null);
        assertEquals("slow", q.poll().value());
        assertEquals("fast", q.poll().value());
        assertEquals("stream-near", q.poll().value());
        assertEquals("stream-far", q.poll().value());
        assertEquals("lookahead", q.poll().value());
        assertNull(q.poll());
    }

    @Test
    void playerOverShareYieldsToOthers() {
        FinalizeQueue<String> q = new FinalizeQueue<>(0.5);
        q.recordSpent(EXPLORER, 9_000_000);
        q.recordSpent(BUILDER, 1_000_000);
        q.add("explorer-near", FinalizeQueue.FAST_PLAYER_SIM, 1, EXPLORER);
        q.add("builder-far", FinalizeQueue.STREAM, 1000, BUILDER);
        assertEquals("builder-far", q.poll().value());
        assertEquals("explorer-near", q.poll().value());
    }

    @Test
    void noCapWhenNothingElseWaits() {
        FinalizeQueue<String> q = new FinalizeQueue<>(0.5);
        q.recordSpent(EXPLORER, 10_000_000);
        q.add("a", FinalizeQueue.FAST_PLAYER_SIM, 1, EXPLORER);
        q.add("b", FinalizeQueue.FAST_PLAYER_SIM, 2, EXPLORER);
        assertEquals("a", q.poll().value());
        assertEquals("b", q.poll().value());
    }

    @Test
    void shareWindowExpiresAfterOneSecond() {
        FinalizeQueue<String> q = new FinalizeQueue<>(0.5);
        q.recordSpent(EXPLORER, 10_000_000);
        q.recordSpent(BUILDER, 1);
        assertEquals(true, q.overShare(EXPLORER));
        for (int i = 0; i < FinalizeQueue.WINDOW_TICKS; i++) {
            q.nextTick();
        }
        assertEquals(false, q.overShare(EXPLORER));
    }
}
