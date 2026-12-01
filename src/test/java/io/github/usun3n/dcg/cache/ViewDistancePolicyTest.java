package io.github.usun3n.dcg.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ViewDistancePolicyTest {
    @Test
    void clampsToSimulationPlusOne() {
        assertEquals(7, ViewDistancePolicy.clamp(16, 6));
        assertEquals(4, ViewDistancePolicy.clamp(4, 6)); // never raises
        assertEquals(2, ViewDistancePolicy.clamp(16, 0)); // vanilla minimum
    }
}
