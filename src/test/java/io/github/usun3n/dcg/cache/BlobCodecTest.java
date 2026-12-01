package io.github.usun3n.dcg.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BlobCodecTest {

    @Test
    void roundTrip() throws IOException {
        byte[] raw = new byte[50_000];
        new Random(1).nextBytes(raw);
        Arrays.fill(raw, 10_000, 40_000, (byte) 7);
        byte[] c = BlobCodec.compress(raw);
        assertEquals(raw.length, BlobCodec.declaredLength(c));
        assertArrayEquals(raw, BlobCodec.decompress(c, raw.length));
    }

    @Test
    void emptyPayload() throws IOException {
        byte[] c = BlobCodec.compress(new byte[0]);
        assertEquals(0, BlobCodec.decompress(c, 10).length);
    }

    @Test
    void rejectsDeclaredLengthOverLimitBeforeInflating() {
        byte[] c = BlobCodec.compress(new byte[1_000_000]);
        assertThrows(IOException.class, () -> BlobCodec.decompress(c, 1000));
    }

    @Test
    void rejectsLyingLength() {
        byte[] c = BlobCodec.compress(new byte[1000]);
        c[3] = (byte) 0xE8 - 1; // declare 999 instead of 1000
        assertThrows(IOException.class, () -> BlobCodec.decompress(c, 10_000));
    }

    @Test
    void rejectsGarbage() {
        byte[] c = {0, 0, 0, 10, 1, 2, 3};
        assertThrows(IOException.class, () -> BlobCodec.decompress(c, 100));
    }

    @Test
    void digestIsStableAndDistinguishes() {
        byte[] a = "hello".getBytes();
        assertEquals(Digest128.of(a), Digest128.of(a.clone()));
        assertNotEquals(Digest128.of(a), Digest128.of("hellp".getBytes()));
    }
}
