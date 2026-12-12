package io.github.usun3n.dcg.cache;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * One {@code r.<rx>.<rz>.dcb} file: blobs for a 32×32 block of chunks (spec §4.2, §4.4).
 * Shared by the server blob store and the client cache DB.
 *
 * <pre>
 * 0      u32  magic "DCB1"
 * 4      u16  format version (1)
 * 6      u8   codec id      ({@link BlobCodec#CODEC_DEFLATE})
 * 7      u8   digest id     ({@link Digest128#ALGORITHM_SHA256_128})
 * 8      1024 × entry (32 B), index = (x &amp; 31) + (z &amp; 31) * 32
 *          u32 offset, u32 length   (length 0 = no blob)
 *          u64 revision             (kept when the blob is removed, so revisions never go backwards)
 *          16B digest of the uncompressed payload
 * 32776  blob data, append-only; compacted when more than half is garbage
 * </pre>
 *
 * Writes append the data first and then overwrite the index entry, so a crash leaves either
 * the old or the new entry, never a dangling one. Not thread-safe across instances; all methods
 * are synchronized on the instance.
 */
public final class BlobRegionFile implements Closeable {
    public static final int MAGIC = 0x44434231; // "DCB1"
    public static final int FORMAT_VERSION = 1;
    public static final int REGION_SIZE = 32;
    public static final int ENTRIES = REGION_SIZE * REGION_SIZE;
    public static final int ENTRY_BYTES = 32;
    public static final int HEADER_BYTES = 8 + ENTRIES * ENTRY_BYTES;
    /** Don't bother compacting files smaller than this. */
    static final long COMPACT_MIN_BYTES = 256 * 1024;

    public record Entry(int offset, int length, long revision, Digest128 digest) {
        static final Entry EMPTY = new Entry(0, 0, 0L, Digest128.ZERO);

        public boolean present() {
            return length > 0;
        }
    }

    /** Result of a server-side put. */
    public record PutResult(long revision, Digest128 digest, boolean changed) {
    }

    private final Path path;
    private FileChannel channel;
    private final Entry[] entries = new Entry[ENTRIES];
    private long liveBytes;

    private BlobRegionFile(Path path) {
        this.path = path;
    }

    public static BlobRegionFile open(Path path) throws IOException {
        BlobRegionFile file = new BlobRegionFile(path);
        file.load();
        return file;
    }

    public static int index(int chunkX, int chunkZ) {
        return (chunkX & (REGION_SIZE - 1)) + (chunkZ & (REGION_SIZE - 1)) * REGION_SIZE;
    }

    public static String fileName(int chunkX, int chunkZ) {
        return "r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".dcb";
    }

    public Path path() {
        return path;
    }

    private void load() throws IOException {
        Files.createDirectories(path.getParent());
        channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        if (channel.size() < HEADER_BYTES) {
            initEmpty();
            return;
        }
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
        readFully(header, 0);
        header.flip();
        int magic = header.getInt();
        int version = header.getShort() & 0xFFFF;
        int codec = header.get() & 0xFF;
        int digest = header.get() & 0xFF;
        if (magic != MAGIC || version != FORMAT_VERSION || codec != BlobCodec.CODEC_DEFLATE
                || digest != Digest128.ALGORITHM_SHA256_128) {
            // Unknown or incompatible: treat as empty and rewrite.
            initEmpty();
            return;
        }
        long size = channel.size();
        liveBytes = 0;
        for (int i = 0; i < ENTRIES; i++) {
            int offset = header.getInt();
            int length = header.getInt();
            long revision = header.getLong();
            Digest128 d = Digest128.read(header);
            if (length < 0 || (length > 0 && (offset < HEADER_BYTES || (long) offset + length > size))) {
                length = 0; // dangling or corrupt entry, drop the blob but keep the revision
                offset = 0;
            }
            entries[i] = new Entry(offset, length, revision, d);
            liveBytes += length;
        }
    }

    private void initEmpty() throws IOException {
        channel.truncate(0);
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
        header.putInt(MAGIC).putShort((short) FORMAT_VERSION)
                .put((byte) BlobCodec.CODEC_DEFLATE).put((byte) Digest128.ALGORITHM_SHA256_128);
        header.position(HEADER_BYTES).flip();
        writeFully(header, 0);
        for (int i = 0; i < ENTRIES; i++) {
            entries[i] = Entry.EMPTY;
        }
        liveBytes = 0;
    }

    public synchronized Entry entry(int index) {
        return entries[index];
    }

    /** Stored (compressed) bytes, as sent on the wire. Null if absent. */
    public synchronized byte[] readStored(int index) throws IOException {
        Entry e = entries[index];
        if (!e.present()) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.allocate(e.length());
        readFully(buf, e.offset());
        return buf.array();
    }

    /**
     * Uncompressed payload, verified against the stored digest. Returns null if absent,
     * corrupt, or larger than {@code maxLength}.
     */
    public byte[] readPayload(int index, int maxLength) throws IOException {
        Entry e;
        byte[] stored;
        synchronized (this) {
            e = entries[index];
            stored = readStored(index);
        }
        if (stored == null) {
            return null;
        }
        try {
            byte[] raw = BlobCodec.decompress(stored, maxLength);
            return Digest128.of(raw).equals(e.digest()) ? raw : null;
        } catch (IOException corrupt) {
            return null;
        }
    }

    /**
     * Server side: store a new payload. The revision is bumped only if the content digest differs
     * from what is stored (spec §4.1).
     */
    public PutResult put(int index, byte[] payload) throws IOException {
        Digest128 digest = Digest128.of(payload);
        synchronized (this) {
            Entry old = entries[index];
            if (old.present() && old.digest().equals(digest)) {
                return new PutResult(old.revision(), digest, false);
            }
        }
        byte[] stored = BlobCodec.compress(payload); // outside the lock
        synchronized (this) {
            Entry old = entries[index];
            if (old.present() && old.digest().equals(digest)) {
                return new PutResult(old.revision(), digest, false);
            }
            long revision = old.revision() + 1;
            writeEntryData(index, revision, digest, stored);
            return new PutResult(revision, digest, true);
        }
    }

    /** Client side: store exactly what the server sent (its revision and digest). */
    public synchronized void putStored(int index, long revision, Digest128 digest, byte[] stored) throws IOException {
        writeEntryData(index, revision, digest, stored);
    }

    /** Drop the blob but keep its revision. */
    public synchronized void remove(int index) throws IOException {
        Entry old = entries[index];
        if (!old.present()) {
            return;
        }
        setEntry(index, new Entry(0, 0, old.revision(), old.digest()));
    }

    public synchronized double garbageRatio() throws IOException {
        long data = channel.size() - HEADER_BYTES;
        return data <= 0 ? 0.0 : 1.0 - (double) liveBytes / data;
    }

    public synchronized long sizeBytes() throws IOException {
        return channel.size();
    }

    /** Rewrite the file without garbage if more than half of the data area is dead. */
    public synchronized boolean compactIfNeeded() throws IOException {
        if (channel.size() < COMPACT_MIN_BYTES || garbageRatio() <= 0.5) {
            return false;
        }
        compact();
        return true;
    }

    synchronized void compact() throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Entry[] moved = new Entry[ENTRIES];
        try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            long pos = HEADER_BYTES;
            for (int i = 0; i < ENTRIES; i++) {
                Entry e = entries[i];
                if (!e.present()) {
                    moved[i] = e.offset() == 0 ? e : new Entry(0, 0, e.revision(), e.digest());
                    continue;
                }
                ByteBuffer buf = ByteBuffer.allocate(e.length());
                readFully(buf, e.offset());
                buf.flip();
                while (buf.hasRemaining()) {
                    pos += out.write(buf, pos);
                }
                moved[i] = new Entry((int) (pos - e.length()), e.length(), e.revision(), e.digest());
            }
            ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
            header.putInt(MAGIC).putShort((short) FORMAT_VERSION)
                    .put((byte) BlobCodec.CODEC_DEFLATE).put((byte) Digest128.ALGORITHM_SHA256_128);
            for (Entry e : moved) {
                putEntry(header, e);
            }
            header.flip();
            long hp = 0;
            while (header.hasRemaining()) {
                hp += out.write(header, hp);
            }
            out.force(true);
        }
        try {
            channel.close();
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
            System.arraycopy(moved, 0, entries, 0, ENTRIES);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best effort
            }
            if (!channel.isOpen()) {
                channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            }
            throw e;
        }
    }

    public synchronized void flush() throws IOException {
        channel.force(false);
    }

    @Override
    public synchronized void close() throws IOException {
        channel.close();
    }

    private void writeEntryData(int index, long revision, Digest128 digest, byte[] stored) throws IOException {
        if (stored.length == 0) {
            throw new IllegalArgumentException("empty blob");
        }
        long offset = channel.size();
        if (offset + stored.length > Integer.MAX_VALUE) {
            compact();
            offset = channel.size();
            if (offset + stored.length > Integer.MAX_VALUE) {
                throw new IOException("blob region file too large: " + path);
            }
        }
        writeFully(ByteBuffer.wrap(stored), offset);
        setEntry(index, new Entry((int) offset, stored.length, revision, digest));
    }

    private void setEntry(int index, Entry e) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(ENTRY_BYTES);
        putEntry(buf, e);
        buf.flip();
        writeFully(buf, 8L + (long) index * ENTRY_BYTES);
        liveBytes += e.length() - entries[index].length();
        entries[index] = e;
    }

    private static void putEntry(ByteBuffer buf, Entry e) {
        buf.putInt(e.offset()).putInt(e.length()).putLong(e.revision());
        e.digest().write(buf);
    }

    private void readFully(ByteBuffer buf, long pos) throws IOException {
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) {
                throw new IOException("unexpected EOF in " + path);
            }
            pos += n;
        }
    }

    private void writeFully(ByteBuffer buf, long pos) throws IOException {
        while (buf.hasRemaining()) {
            pos += channel.write(buf, pos);
        }
    }
}
