package io.github.usun3n.dcg.cache;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Compression of blob payloads.
 *
 * <p>Wire/disk form: {@code u32 uncompressedLength} followed by the compressed bytes.
 * The declared length is checked against a caller-supplied limit <em>before</em> inflating
 * (decompression-bomb guard, spec §9.1).
 *
 * <p>v1 uses Deflate at level 1 (JDK only). The codec id is stored in each {@code .dcb}
 * header so it can later be switched to LZ4.
 */
public final class BlobCodec {
    public static final int CODEC_DEFLATE = 1;

    private static final ThreadLocal<Deflater> DEFLATER = ThreadLocal.withInitial(() -> new Deflater(1));
    private static final ThreadLocal<Inflater> INFLATER = ThreadLocal.withInitial(Inflater::new);

    private BlobCodec() {
    }

    public static byte[] compress(byte[] raw) {
        Deflater deflater = DEFLATER.get();
        deflater.reset();
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 3) + 4);
        out.write(raw.length >>> 24);
        out.write(raw.length >>> 16);
        out.write(raw.length >>> 8);
        out.write(raw.length);
        byte[] buf = new byte[8192];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** Declared uncompressed length, or -1 if the input is too short. */
    public static int declaredLength(byte[] compressed) {
        if (compressed.length < 4) {
            return -1;
        }
        return ByteBuffer.wrap(compressed, 0, 4).getInt();
    }

    public static byte[] decompress(byte[] compressed, int maxLength) throws IOException {
        int length = declaredLength(compressed);
        if (length < 0 || length > maxLength) {
            throw new IOException("declared blob length " + length + " outside [0, " + maxLength + "]");
        }
        Inflater inflater = INFLATER.get();
        inflater.reset();
        inflater.setInput(compressed, 4, compressed.length - 4);
        byte[] out = new byte[length];
        try {
            int pos = 0;
            while (pos < length) {
                int n = inflater.inflate(out, pos, length - pos);
                if (n == 0) {
                    if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IOException("truncated blob: " + pos + " of " + length + " bytes");
                    }
                }
                pos += n;
            }
            if (!inflater.finished()) {
                // Must end exactly at the declared length.
                byte[] probe = new byte[1];
                if (inflater.inflate(probe) > 0 || !inflater.finished()) {
                    throw new IOException("blob longer than declared length " + length);
                }
            }
        } catch (DataFormatException e) {
            throw new IOException("corrupt blob", e);
        }
        return out;
    }
}
