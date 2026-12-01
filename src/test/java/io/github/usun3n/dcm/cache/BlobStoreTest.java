package io.github.usun3n.dcm.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BlobStoreTest {
    @TempDir
    Path dir;

    private static byte[] payload(int seed) {
        byte[] b = new byte[4096];
        new Random(seed).nextBytes(b);
        return b;
    }

    @Test
    void dimensionsAndRegionsAreSeparate() throws IOException {
        try (BlobStore s = BlobStore.open(dir, 3465)) {
            s.put("minecraft:overworld", 0, 0, payload(1));
            s.put("minecraft:the_nether", 0, 0, payload(2));
            s.put("minecraft:overworld", -1, -1, payload(3));
            assertArrayEquals(payload(1), s.readPayload("minecraft:overworld", 0, 0, 1 << 20));
            assertArrayEquals(payload(2), s.readPayload("minecraft:the_nether", 0, 0, 1 << 20));
            assertArrayEquals(payload(3), s.readPayload("minecraft:overworld", -1, -1, 1 << 20));
            assertNull(s.readPayload("minecraft:the_end", 0, 0, 1 << 20));
            assertFalse(s.entry("minecraft:the_end", 0, 0).present());
        }
        assertTrue(Files.exists(dir.resolve("minecraft/overworld/r.-1.-1.dcb")));
    }

    @Test
    void dataVersionChangeWipesStore() throws IOException {
        try (BlobStore s = BlobStore.open(dir, 3465)) {
            s.put("minecraft:overworld", 0, 0, payload(1));
        }
        try (BlobStore s = BlobStore.open(dir, 3465)) {
            assertEquals(1, s.entry("minecraft:overworld", 0, 0).revision());
        }
        try (BlobStore s = BlobStore.open(dir, 3700)) {
            assertFalse(s.entry("minecraft:overworld", 0, 0).present());
            assertEquals(0, s.entry("minecraft:overworld", 0, 0).revision());
        }
    }

    @Test
    void diskLimitEvictsOldestFiles() throws IOException {
        try (BlobStore s = BlobStore.open(dir, 3465)) {
            for (int r = 0; r < 5; r++) {
                s.put("minecraft:overworld", r * 32, 0, payload(r));
            }
            long total;
            try (Stream<Path> files = Files.walk(dir)) {
                total = files.filter(p -> p.toString().endsWith(".dcb")).mapToLong(p -> p.toFile().length()).sum();
            }
            s.enforceDiskLimit(total / 2);
            long remaining;
            try (Stream<Path> files = Files.walk(dir)) {
                remaining = files.filter(p -> p.toString().endsWith(".dcb")).mapToLong(p -> p.toFile().length()).sum();
            }
            assertTrue(remaining <= total / 2);
            // the store still works after eviction
            s.put("minecraft:overworld", 0, 0, payload(9));
            assertArrayEquals(payload(9), s.readPayload("minecraft:overworld", 0, 0, 1 << 20));
        }
    }
}
