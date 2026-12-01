package io.github.usun3n.dcg.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BlobRegionFileTest {
    @TempDir
    Path dir;

    private static byte[] payload(int seed, int size) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    @Test
    void indexAndFileNameHandleNegatives() {
        assertEquals(0, BlobRegionFile.index(0, 0));
        assertEquals(31, BlobRegionFile.index(-1, 0));
        assertEquals(31 * 32, BlobRegionFile.index(0, -1));
        assertEquals("r.-1.0.dcb", BlobRegionFile.fileName(-1, 31));
        assertEquals("r.0.-2.dcb", BlobRegionFile.fileName(5, -33));
    }

    @Test
    void revisionBumpsOnlyWhenContentChanges() throws IOException {
        try (BlobRegionFile f = BlobRegionFile.open(dir.resolve("r.0.0.dcb"))) {
            var r1 = f.put(5, payload(1, 3000));
            assertTrue(r1.changed());
            assertEquals(1, r1.revision());

            var r2 = f.put(5, payload(1, 3000));
            assertFalse(r2.changed());
            assertEquals(1, r2.revision());

            var r3 = f.put(5, payload(2, 3000));
            assertTrue(r3.changed());
            assertEquals(2, r3.revision());
            assertArrayEquals(payload(2, 3000), f.readPayload(5, 1 << 20));
        }
    }

    @Test
    void survivesReopen() throws IOException {
        Path p = dir.resolve("r.0.0.dcb");
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            f.put(0, payload(1, 100));
            f.put(1023, payload(2, 5000));
            f.put(1023, payload(3, 5000));
        }
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            assertEquals(1, f.entry(0).revision());
            assertEquals(2, f.entry(1023).revision());
            assertArrayEquals(payload(3, 5000), f.readPayload(1023, 1 << 20));
            assertFalse(f.entry(7).present());
        }
    }

    @Test
    void removeKeepsRevision() throws IOException {
        try (BlobRegionFile f = BlobRegionFile.open(dir.resolve("r.0.0.dcb"))) {
            f.put(3, payload(1, 100));
            f.put(3, payload(2, 100));
            f.remove(3);
            assertFalse(f.entry(3).present());
            assertNull(f.readPayload(3, 1 << 20));
            assertEquals(3, f.put(3, payload(4, 100)).revision());
        }
    }

    @Test
    void storedBytesRoundTripToAnotherFile() throws IOException {
        try (BlobRegionFile server = BlobRegionFile.open(dir.resolve("server.dcb"));
             BlobRegionFile client = BlobRegionFile.open(dir.resolve("client.dcb"))) {
            var r = server.put(9, payload(5, 4000));
            client.putStored(9, r.revision(), r.digest(), server.readStored(9));
            assertEquals(r.revision(), client.entry(9).revision());
            assertArrayEquals(payload(5, 4000), client.readPayload(9, 1 << 20));
        }
    }

    @Test
    void corruptBlobReadsAsAbsent() throws IOException {
        Path p = dir.resolve("r.0.0.dcb");
        int offset;
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            f.put(2, payload(1, 2000));
            offset = f.entry(2).offset();
        }
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}), offset + 20);
        }
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            assertNull(f.readPayload(2, 1 << 20));
        }
    }

    @Test
    void danglingEntryIsDroppedButRevisionKept() throws IOException {
        Path p = dir.resolve("r.0.0.dcb");
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            f.put(4, payload(1, 2000));
        }
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.WRITE)) {
            ch.truncate(BlobRegionFile.HEADER_BYTES + 10);
        }
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            assertFalse(f.entry(4).present());
            assertEquals(1, f.entry(4).revision());
        }
    }

    @Test
    void compactionReclaimsGarbageAndKeepsData() throws IOException {
        Path p = dir.resolve("r.0.0.dcb");
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            for (int round = 0; round < 6; round++) {
                for (int i = 0; i < 20; i++) {
                    f.put(i, payload(round * 100 + i, 20_000));
                }
            }
            long before = f.sizeBytes();
            assertTrue(f.garbageRatio() > 0.5);
            assertTrue(f.compactIfNeeded());
            assertTrue(f.sizeBytes() < before);
            assertTrue(f.garbageRatio() < 0.01);
            for (int i = 0; i < 20; i++) {
                assertArrayEquals(payload(500 + i, 20_000), f.readPayload(i, 1 << 20));
                assertEquals(6, f.entry(i).revision());
            }
        }
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            assertArrayEquals(payload(519, 20_000), f.readPayload(19, 1 << 20));
        }
        assertFalse(Files.exists(dir.resolve("r.0.0.dcb.tmp")));
    }

    @Test
    void foreignFileIsReset() throws IOException {
        Path p = dir.resolve("r.0.0.dcb");
        Files.write(p, new byte[BlobRegionFile.HEADER_BYTES + 100]);
        try (BlobRegionFile f = BlobRegionFile.open(p)) {
            assertFalse(f.entry(0).present());
            assertEquals(1, f.put(0, payload(1, 10)).revision());
        }
    }
}
