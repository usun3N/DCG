package io.github.usun3n.dcg.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SpiralCursorTest {

    @Test
    void visitsEveryTileOfEachRingExactlyOnceInOrder() {
        SpiralCursor c = new SpiralCursor();
        Set<Long> seen = new HashSet<>();
        int maxRingSoFar = 0;
        // rings 0..10 contain (2*10+1)^2 tiles
        int total = 21 * 21;
        for (int i = 0; i < total; i++) {
            assertTrue(seen.add(((long) c.x() << 32) ^ (c.z() & 0xffffffffL)), "revisited " + c.x() + "," + c.z());
            assertTrue(c.ring() >= maxRingSoFar - 0 || c.ring() == maxRingSoFar);
            assertTrue(c.ring() <= maxRingSoFar + 1, "skipped a ring");
            maxRingSoFar = Math.max(maxRingSoFar, c.ring());
            c.advance();
        }
        for (int x = -10; x <= 10; x++) {
            for (int z = -10; z <= 10; z++) {
                assertTrue(seen.contains(((long) x << 32) ^ (z & 0xffffffffL)), "missed " + x + "," + z);
            }
        }
    }

    @Test
    void resumesFromIndex() {
        SpiralCursor a = new SpiralCursor();
        for (int i = 0; i < 137; i++) {
            a.advance();
        }
        SpiralCursor b = SpiralCursor.at(137);
        assertEquals(a.x(), b.x());
        assertEquals(a.z(), b.z());
        a.advance();
        b.advance();
        assertEquals(a.x(), b.x());
        assertEquals(a.z(), b.z());
    }
}
