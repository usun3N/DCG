package io.github.usun3n.dcm.task;

/**
 * Pure-Java player motion estimation and B1 tile priority scoring.
 * Kept free of Minecraft registries so unit tests can exercise it directly.
 */
public final class B1Planner {
    /** Minimum horizontal speed (blocks/s) to treat a player as moving directionally. */
    public static final double MOVING_SPEED_THRESHOLD = 2.0;
    /** Above this speed (blocks/s), tiles about to enter the server tracking ring are deprioritized. */
    public static final double FAST_SPEED_THRESHOLD = 6.0;
    /** Minimum lead time (seconds) to the server tracking boundary for a fast-moving player's front tiles. */
    public static final double MIN_LEAD_SECONDS = 0.75;
    /** Extra chunks outside the tracking radius where vanilla already creates neighbor holders. */
    public static final int TRACK_MARGIN_CHUNKS = 2;
    /** Ignore instantaneous speeds above this (teleports). */
    private static final double TELEPORT_SPEED_THRESHOLD = 120.0;
    private static final long MAX_SAMPLE_DT_MS = 2000L;

    private B1Planner() {
    }

    /** Tracks a player's smoothed horizontal velocity from server-side position samples. */
    public static final class Motion {
        private Object dim;
        private double x;
        private double z;
        private long timeMs;
        private double vx;
        private double vz;
        private boolean initialized;

        public void update(Object dim, double x, double z, long nowMs) {
            if (!initialized || dim != this.dim) {
                reset(dim, x, z, nowMs);
                return;
            }
            long dt = nowMs - this.timeMs;
            if (dt <= 0) {
                return;
            }
            if (dt > MAX_SAMPLE_DT_MS) {
                reset(dim, x, z, nowMs);
                return;
            }
            double dtSec = dt / 1000.0;
            double instVx = (x - this.x) / dtSec;
            double instVz = (z - this.z) / dtSec;
            if (Math.hypot(instVx, instVz) > TELEPORT_SPEED_THRESHOLD) {
                reset(dim, x, z, nowMs);
                return;
            }
            this.vx = this.vx * 0.4 + instVx * 0.6;
            this.vz = this.vz * 0.4 + instVz * 0.6;
            this.x = x;
            this.z = z;
            this.timeMs = nowMs;
        }

        private void reset(Object dim, double x, double z, long nowMs) {
            this.dim = dim;
            this.x = x;
            this.z = z;
            this.timeMs = nowMs;
            this.vx = 0.0;
            this.vz = 0.0;
            this.initialized = true;
        }

        public double vx() {
            return vx;
        }

        public double vz() {
            return vz;
        }

        public double speed() {
            return Math.hypot(vx, vz);
        }
    }

    /**
     * Computes a priority score (lower = schedule sooner) for a candidate B1 tile.
     *
     * <p>When moving, tiles ahead of the player with enough lead time before entering the server's
     * tracking ring come first, weighted by lateral offset so the forward corridor is filled before
     * side or rear tiles. Tiles that are already too close to finish in time during fast movement
     * are pushed behind reachable ahead tiles so workers do not waste work on doomed chunks.
     */
    public static double tileScore(double px, double pz, double vx, double vz, double lookX, double lookZ,
                                   double tileCenterX, double tileCenterZ, int trackChunks) {
        double dx = tileCenterX - px;
        double dz = tileCenterZ - pz;
        double dist = Math.hypot(dx, dz);
        double trackRadius = (trackChunks + TRACK_MARGIN_CHUNKS) * 16.0;
        double speed = Math.hypot(vx, vz);

        if (speed >= MOVING_SPEED_THRESHOLD) {
            double dirX = vx / speed;
            double dirZ = vz / speed;
            double ahead = dx * dirX + dz * dirZ;
            double side = Math.abs(dx * dirZ - dz * dirX);

            if (ahead < 0.0) {
                return 30.0 + dist / 16.0;
            }
            double etaToTrack = (dist - trackRadius) / speed;
            double sidePenalty = (side / 16.0) * 0.6;
            if (speed >= FAST_SPEED_THRESHOLD && etaToTrack < MIN_LEAD_SECONDS) {
                return 12.0 + Math.max(0.0, MIN_LEAD_SECONDS - etaToTrack) * 4.0 + sidePenalty;
            }
            return Math.max(0.0, etaToTrack) + sidePenalty;
        }

        double cos = dist > 1e-3 ? (dx * lookX + dz * lookZ) / dist : 0.0;
        return Math.max(0.0, dist - trackRadius) / 4.3 * (1.15 - 0.3 * Math.max(0.0, cos));
    }
}
