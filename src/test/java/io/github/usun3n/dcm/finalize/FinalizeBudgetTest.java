package io.github.usun3n.dcm.finalize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FinalizeBudgetTest {
    private static final long MS = 1_000_000L;

    private static void ticks(FinalizeBudget b, int n, long msptMs) {
        for (int i = 0; i < n; i++) {
            b.beginTick();
            b.endTick(msptMs * MS);
        }
    }

    @Test
    void budgetGatesStartNotCompletion() {
        FinalizeBudget b = new FinalizeBudget(5, 1, 40, 30);
        b.beginTick();
        assertTrue(b.canStart());
        b.spend(4 * MS);
        assertTrue(b.canStart());
        b.spend(3 * MS); // one item overran: allowed, but nothing more this tick
        assertFalse(b.canStart());
        b.endTick(20 * MS);
        b.beginTick();
        assertTrue(b.canStart());
    }

    @Test
    void halvesUnderLoadAtMostOncePerWindowDownToMin() {
        FinalizeBudget b = new FinalizeBudget(8, 1, 40, 30);
        ticks(b, 1, 50); // reacts on the first overloaded tick
        assertEquals(4 * MS, b.budgetNanos());
        ticks(b, 19, 50); // then waits a full window before halving again
        assertEquals(4 * MS, b.budgetNanos());
        ticks(b, 1, 50);
        assertEquals(2 * MS, b.budgetNanos());
        ticks(b, 200, 50);
        assertEquals(1 * MS, b.budgetNanos());
    }

    @Test
    void recoversOneMsPerSecondWhenCalm() {
        FinalizeBudget b = new FinalizeBudget(5, 1, 40, 30);
        ticks(b, 100, 60);
        assertEquals(1 * MS, b.budgetNanos());
        // 20 ticks of calm average first (window still contains slow ticks), then +1 ms per 20 ticks
        ticks(b, 20, 10);
        long afterWindow = b.budgetNanos();
        ticks(b, 20, 10);
        assertEquals(afterWindow + MS, b.budgetNanos());
        ticks(b, 200, 10);
        assertEquals(5 * MS, b.budgetNanos());
    }

    @Test
    void holdsBetweenThresholds() {
        FinalizeBudget b = new FinalizeBudget(5, 1, 40, 30);
        ticks(b, 40, 50);
        ticks(b, 20, 35); // let the 20-tick average settle at 35 ms
        long reduced = b.budgetNanos();
        ticks(b, 200, 35);
        assertEquals(reduced, b.budgetNanos());
    }
}
