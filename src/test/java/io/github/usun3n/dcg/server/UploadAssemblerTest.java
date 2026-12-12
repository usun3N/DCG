package io.github.usun3n.dcg.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.usun3n.dcg.cache.Digest128;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UploadAssemblerTest {
    private static final UUID P = new UUID(1, 2);

    @Test
    void reassemblesInAnyOrderAndChecksDigest() {
        UploadAssembler u = new UploadAssembler();
        byte[] all = new byte[70_000];
        for (int i = 0; i < all.length; i++) {
            all[i] = (byte) i;
        }
        byte[][] parts = {Arrays.copyOfRange(all, 0, 30_000), Arrays.copyOfRange(all, 30_000, 60_000),
                Arrays.copyOfRange(all, 60_000, 70_000)};
        assertTrue(u.fragment(P, 5, 2, 3, parts[2]));
        assertTrue(u.fragment(P, 5, 0, 3, parts[0]));
        assertTrue(u.fragment(P, 5, 1, 3, parts[1]));
        Digest128 d = Digest128.of(all);
        assertArrayEquals(all, u.complete(P, 5, 1 << 20, d.hi(), d.lo()));
    }

    @Test
    void rejectsWrongDigestMissingPartsAndDuplicates() {
        UploadAssembler u = new UploadAssembler();
        assertTrue(u.fragment(P, 1, 0, 2, new byte[] {1}));
        assertNull(u.complete(P, 1, 100, 0, 0)); // incomplete
        assertTrue(u.fragment(P, 2, 0, 1, new byte[] {1}));
        assertNull(u.complete(P, 2, 100, 0, 0)); // bad digest
        assertTrue(u.fragment(P, 3, 0, 2, new byte[] {1}));
        assertFalse(u.fragment(P, 3, 0, 2, new byte[] {1})); // duplicate index
        assertFalse(u.fragment(P, 4, 3, 2, new byte[] {1})); // index out of range
    }

    @Test
    void enforcesSizeLimitOnComplete() {
        UploadAssembler u = new UploadAssembler();
        byte[] data = new byte[1000];
        assertTrue(u.fragment(P, 9, 0, 1, data));
        Digest128 d = Digest128.of(data);
        assertNull(u.complete(P, 9, 999, d.hi(), d.lo()));
    }

    @Test
    void rejectsTotalExceedingMaxUploadBytes() {
        UploadAssembler u = new UploadAssembler();
        assertFalse(u.fragment(P, 10, 0, 100_000, new byte[] {1}));
    }
}
