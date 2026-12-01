package io.github.usun3n.dcg.schedule;

/**
 * Square spiral over tile coordinates, centred on (0,0): (0,0), (1,0), (1,1), (0,1), (-1,1), …
 * The full state is a single index, so it can be persisted and resumed (spec §6A.1).
 */
public final class SpiralCursor {
    private long index;
    private int x;
    private int z;
    private int dx = 1;
    private int dz;
    private int segmentLength = 1;
    private int segmentPassed;
    private int segmentsDone;

    public SpiralCursor() {
    }

    public static SpiralCursor at(long index) {
        SpiralCursor c = new SpiralCursor();
        for (long i = 0; i < index; i++) {
            c.advance();
        }
        return c;
    }

    public long index() {
        return index;
    }

    public int x() {
        return x;
    }

    public int z() {
        return z;
    }

    /** Chebyshev ring of the current position. */
    public int ring() {
        return Math.max(Math.abs(x), Math.abs(z));
    }

    public void advance() {
        x += dx;
        z += dz;
        index++;
        if (++segmentPassed == segmentLength) {
            segmentPassed = 0;
            int t = dx;
            dx = -dz;
            dz = t;
            if (++segmentsDone % 2 == 0) {
                segmentLength++;
            }
        }
    }
}
