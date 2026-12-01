package io.github.usun3n.dcm.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class B1PlannerTest {

    @Test
    void motionEstimatesVelocityAndResetsOnTeleportOrDimensionChange() {
        B1Planner.Motion m = new B1Planner.Motion();
        Object overworld = "overworld";
        Object nether = "nether";

        m.update(overworld, 0, 0, 1000);
        assertEquals(0.0, m.speed(), 1e-6);

        // 20 blocks/sec along +X over several 250ms samples
        for (int i = 1; i <= 6; i++) {
            m.update(overworld, i * 5.0, 0, 1000 + i * 250L);
        }
        assertTrue(m.vx() > 19.0 && m.vx() < 21.0, "vx=" + m.vx());
        assertEquals(0.0, m.vz(), 1e-6);

        // Teleport spike resets velocity
        m.update(overworld, 30_000.0, 30_000.0, 2750L);
        assertEquals(0.0, m.speed(), 1e-6);

        // Resume moving then switch dimension -> reset
        m.update(overworld, 30_005.0, 30_000.0, 3000L);
        assertTrue(m.speed() > 10.0);
        m.update(nether, 30_010.0, 30_000.0, 3250L);
        assertEquals(0.0, m.speed(), 1e-6);
    }

    @Test
    void movingPlayerPrefersForwardCorridorOverSideAndRear() {
        int track = 7;
        double vx = 22.0, vz = 0.0; // creative flight +X
        double lookX = 1.0, lookZ = 0.0;

        // Track boundary with margin = (7 + 2) * 16 = 144 blocks.
        // At 22 b/s, 2 seconds ahead of boundary = 144 + 44 = 188 blocks.
        double forwardReachable = B1Planner.tileScore(0, 0, vx, vz, lookX, lookZ, 192, 0, track);
        double side = B1Planner.tileScore(0, 0, vx, vz, lookX, lookZ, 192, 128, track);
        double rear = B1Planner.tileScore(0, 0, vx, vz, lookX, lookZ, -192, 0, track);

        assertTrue(forwardReachable < side, "forward=" + forwardReachable + " side=" + side);
        assertTrue(side < rear, "side=" + side + " rear=" + rear);
    }

    @Test
    void fastFlightDeprioritizesDoomedCloseTilesBelowReachableAheadTiles() {
        int track = 7;
        double vx = 22.0, vz = 0.0;
        double lookX = 1.0, lookZ = 0.0;

        // 150 blocks is only 6 blocks (~0.27s) ahead of the 144-block tracking boundary -> doomed
        double tooClose = B1Planner.tileScore(0, 0, vx, vz, lookX, lookZ, 150, 0, track);
        // 192 blocks is ~2.18s ahead -> reachable
        double reachable = B1Planner.tileScore(0, 0, vx, vz, lookX, lookZ, 192, 0, track);

        assertTrue(reachable < tooClose, "reachable=" + reachable + " tooClose=" + tooClose);
    }

    @Test
    void stationaryPlayerPrefersLookDirectionAndCloserTiles() {
        int track = 7;
        double frontNear = B1Planner.tileScore(0, 0, 0, 0, 1.0, 0.0, 192, 0, track);
        double backNear = B1Planner.tileScore(0, 0, 0, 0, 1.0, 0.0, -192, 0, track);
        double frontFar = B1Planner.tileScore(0, 0, 0, 0, 1.0, 0.0, 320, 0, track);

        assertTrue(frontNear < backNear, "frontNear=" + frontNear + " backNear=" + backNear);
        assertTrue(frontNear < frontFar, "frontNear=" + frontNear + " frontFar=" + frontFar);
    }
}
