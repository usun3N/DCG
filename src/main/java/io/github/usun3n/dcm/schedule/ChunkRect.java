package io.github.usun3n.dcm.schedule;

/**
 * Inclusive rectangle of chunk coordinates.
 */
public record ChunkRect(int minX, int minZ, int maxX, int maxZ) {
    public ChunkRect {
        if (maxX < minX || maxZ < minZ) {
            throw new IllegalArgumentException("empty rect: " + minX + "," + minZ + " .. " + maxX + "," + maxZ);
        }
    }

    public ChunkRect expand(int n) {
        return new ChunkRect(minX - n, minZ - n, maxX + n, maxZ + n);
    }

    public boolean contains(int x, int z) {
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    public boolean intersects(ChunkRect o) {
        return minX <= o.maxX && o.minX <= maxX && minZ <= o.maxZ && o.minZ <= maxZ;
    }

    public int width() {
        return maxX - minX + 1;
    }

    public int depth() {
        return maxZ - minZ + 1;
    }

    public long area() {
        return (long) width() * depth();
    }
}
