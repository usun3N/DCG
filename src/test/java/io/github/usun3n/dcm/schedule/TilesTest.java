package io.github.usun3n.dcm.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TilesTest {

    @Test
    void tileCoordFloorsNegatives() {
        assertEquals(0, Tiles.tileCoord(0, 4));
        assertEquals(0, Tiles.tileCoord(3, 4));
        assertEquals(1, Tiles.tileCoord(4, 4));
        assertEquals(-1, Tiles.tileCoord(-1, 4));
        assertEquals(-1, Tiles.tileCoord(-4, 4));
        assertEquals(-2, Tiles.tileCoord(-5, 4));
    }

    @Test
    void tileRectCoversExactlyItsChunks() {
        ChunkRect r = Tiles.tileRect(-1, 2, 4);
        assertEquals(new ChunkRect(-4, 8, -1, 11), r);
        assertEquals(16, r.area());
    }

    @Test
    void adjacentPregenLocksOverlap() {
        ChunkRect a = Tiles.pregenLockRange(0, 0, 8);
        assertTrue(a.intersects(Tiles.pregenLockRange(1, 0, 8)));
        assertTrue(a.intersects(Tiles.pregenLockRange(1, 1, 8)));
        assertTrue(a.intersects(Tiles.pregenLockRange(-1, 0, 8)));
    }

    @Test
    void sameColourPregenLocksNeverOverlap() {
        for (int size = 2; size <= 8; size++) {
            for (int ax = -3; ax <= 3; ax++) {
                for (int az = -3; az <= 3; az++) {
                    for (int bx = -3; bx <= 3; bx++) {
                        for (int bz = -3; bz <= 3; bz++) {
                            if ((ax == bx && az == bz) || Tiles.colour(ax, az) != Tiles.colour(bx, bz)) {
                                continue;
                            }
                            assertFalse(
                                    Tiles.pregenLockRange(ax, az, size).intersects(Tiles.pregenLockRange(bx, bz, size)),
                                    "size=" + size + " a=" + ax + "," + az + " b=" + bx + "," + bz);
                        }
                    }
                }
            }
        }
    }

    @Test
    void sizeOneBreaksTheColourScheme() {
        // Documents why pregen.tileSize has a minimum of 2.
        assertTrue(Tiles.pregenLockRange(0, 0, 1).intersects(Tiles.pregenLockRange(2, 0, 1)));
    }
}
