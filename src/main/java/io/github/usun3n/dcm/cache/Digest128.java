package io.github.usun3n.dcm.cache;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 128-bit content digest (spec §4.1, §9.2).
 *
 * <p>v1 implementation: first 128 bits of SHA-256 (JDK only, no extra dependency).
 * The algorithm id is recorded in each {@code .dcb} header so it can later be switched to xxHash3-128.
 */
public record Digest128(long hi, long lo) {
    public static final Digest128 ZERO = new Digest128(0L, 0L);
    public static final int BYTES = 16;
    /** Algorithm id stored in file headers. */
    public static final int ALGORITHM_SHA256_128 = 1;

    private static final ThreadLocal<MessageDigest> SHA256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    });

    public static Digest128 of(byte[] data) {
        return of(data, 0, data.length);
    }

    public static Digest128 of(byte[] data, int offset, int length) {
        MessageDigest md = SHA256.get();
        md.reset();
        md.update(data, offset, length);
        ByteBuffer buf = ByteBuffer.wrap(md.digest());
        return new Digest128(buf.getLong(), buf.getLong());
    }

    public static Digest128 read(ByteBuffer buf) {
        return new Digest128(buf.getLong(), buf.getLong());
    }

    public void write(ByteBuffer buf) {
        buf.putLong(hi).putLong(lo);
    }

    public boolean isZero() {
        return hi == 0L && lo == 0L;
    }

    @Override
    public String toString() {
        HexFormat hex = HexFormat.of();
        return hex.toHexDigits(hi) + hex.toHexDigits(lo);
    }
}
