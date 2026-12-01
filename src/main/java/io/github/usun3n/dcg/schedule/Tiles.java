package io.github.usun3n.dcg.schedule;

/**
 * Tile arithmetic for task assignment and locking (spec §3.4, §6A.2).
 *
 * <p>A tile is a {@code size × size} block of chunks aligned to multiples of {@code size}.
 * Pregen tasks write to the tile plus a 1-chunk ring, so neighbouring tiles' lock ranges
 * overlap. Tiles are split into 4 colours by {@code (tx mod 2, tz mod 2)}; two distinct tiles
 * of the same colour never have overlapping lock ranges as long as {@code size >= 2}.
 */
public final class Tiles {
    private Tiles() {
    }

    public static int tileCoord(int chunkCoord, int size) {
        return Math.floorDiv(chunkCoord, size);
    }

    public static ChunkRect tileRect(int tileX, int tileZ, int size) {
        int minX = tileX * size;
        int minZ = tileZ * size;
        return new ChunkRect(minX, minZ, minX + size - 1, minZ + size - 1);
    }

    /** Colour 0..3 for the 4-colour lock scheme. */
    public static int colour(int tileX, int tileZ) {
        return Math.floorMod(tileX, 2) | (Math.floorMod(tileZ, 2) << 1);
    }

    /** B1: output/lock range is the tile itself (only absent chunks are generated). */
    public static ChunkRect b1LockRange(int tileX, int tileZ, int size) {
        return tileRect(tileX, tileZ, size);
    }

    /** P: tile decorated to FEATURES, ring of 1 left at LIQUID_CARVERS with spill-over. */
    public static ChunkRect pregenLockRange(int tileX, int tileZ, int size) {
        return tileRect(tileX, tileZ, size).expand(1);
    }
}
