package io.github.usun3n.dcg.cache;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * A directory of {@link BlobRegionFile}s, one sub-directory per dimension.
 * Used as the server blob store ({@code world/dcg/blobs}) and the client cache DB
 * ({@code .minecraft/dcg-cache/<worldId>}).
 *
 * <p>All operations are synchronized on the store; callers are expected to use it from one
 * I/O thread (server) or a small number of threads (client). Open files are kept in an LRU.
 */
public final class BlobStore implements AutoCloseable {
    private static final String META_FILE = "meta.properties";
    private static final int MAX_OPEN_FILES = 64;
    private static final long TOUCH_INTERVAL_MS = 60_000;

    private final Path root;
    private final String epoch;
    private final LinkedHashMap<Path, BlobRegionFile> open = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Path, Long> lastTouch = new HashMap<>();

    private BlobStore(Path root, String epoch) {
        this.root = root;
        this.epoch = epoch;
    }

    /**
     * Open (or create) a store. If it was written under a different {@code compatKey}, it is wiped
     * first (spec §4.2, §4.4).
     *
     * <p>Blobs are chunk packets, which carry numeric block-state, biome and block-entity-type ids.
     * Those ids change whenever the mod set changes, so the key must include them, not only the
     * DataVersion (see {@link RegistryIdHash}). A store created anew gets a fresh {@link #epoch()}:
     * revisions restart at 1, so clients must not trust revisions from an earlier epoch.
     */
    public static BlobStore open(Path root, String compatKey) throws IOException {
        Files.createDirectories(root);
        Path meta = root.resolve(META_FILE);
        Properties props = new Properties();
        if (Files.exists(meta)) {
            try (InputStream in = Files.newInputStream(meta)) {
                props.load(in);
            }
        }
        String format = Integer.toString(BlobRegionFile.FORMAT_VERSION);
        String epoch = props.getProperty("epoch");
        if (!compatKey.equals(props.getProperty("key")) || !format.equals(props.getProperty("format")) || epoch == null) {
            deleteTree(root);
            Files.createDirectories(root);
            epoch = java.util.UUID.randomUUID().toString();
            props.clear();
            props.setProperty("key", compatKey);
            props.setProperty("format", format);
            props.setProperty("epoch", epoch);
            try (OutputStream out = Files.newOutputStream(meta)) {
                props.store(out, "dcg blob store");
            }
        }
        return new BlobStore(root, epoch);
    }

    public Path root() {
        return root;
    }

    /** Random id issued when this store was (re)created; revisions are only comparable within one epoch. */
    public String epoch() {
        return epoch;
    }

    /** "minecraft:the_nether" → root/minecraft/the_nether */
    public Path dimensionDir(String dimension) {
        int colon = dimension.indexOf(':');
        String ns = colon < 0 ? "minecraft" : dimension.substring(0, colon);
        String path = colon < 0 ? dimension : dimension.substring(colon + 1);
        return root.resolve(ns).resolve(path);
    }

    public synchronized BlobRegionFile.Entry entry(String dimension, int x, int z) throws IOException {
        BlobRegionFile f = file(dimension, x, z, false);
        return f == null ? BlobRegionFile.Entry.EMPTY : f.entry(BlobRegionFile.index(x, z));
    }

    public synchronized BlobRegionFile.PutResult put(String dimension, int x, int z, byte[] payload) throws IOException {
        BlobRegionFile f = file(dimension, x, z, true);
        BlobRegionFile.PutResult r = f.put(BlobRegionFile.index(x, z), payload);
        if (r.changed()) {
            f.compactIfNeeded();
        }
        return r;
    }

    public synchronized void putStored(String dimension, int x, int z, long revision, Digest128 digest, byte[] stored)
            throws IOException {
        BlobRegionFile f = file(dimension, x, z, true);
        f.putStored(BlobRegionFile.index(x, z), revision, digest, stored);
        f.compactIfNeeded();
        touch(f);
    }

    public synchronized byte[] readStored(String dimension, int x, int z) throws IOException {
        BlobRegionFile f = file(dimension, x, z, false);
        if (f == null) {
            return null;
        }
        touch(f);
        return f.readStored(BlobRegionFile.index(x, z));
    }

    public synchronized byte[] readPayload(String dimension, int x, int z, int maxLength) throws IOException {
        BlobRegionFile f = file(dimension, x, z, false);
        if (f == null) {
            return null;
        }
        touch(f);
        return f.readPayload(BlobRegionFile.index(x, z), maxLength);
    }

    public synchronized void remove(String dimension, int x, int z) throws IOException {
        BlobRegionFile f = file(dimension, x, z, false);
        if (f != null) {
            f.remove(BlobRegionFile.index(x, z));
        }
    }

    /**
     * Client side: delete least-recently-accessed region files until the store is within
     * {@code maxBytes} (spec §4.4).
     */
    public synchronized void enforceDiskLimit(long maxBytes) throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(p -> p.getFileName().toString().endsWith(".dcb")).forEach(files::add);
        }
        long total = 0;
        List<Object[]> info = new ArrayList<>();
        for (Path p : files) {
            try {
                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                total += a.size();
                info.add(new Object[] {p, a.lastModifiedTime(), a.size()});
            } catch (NoSuchFileException ignored) {
                // raced with deletion
            }
        }
        if (total <= maxBytes) {
            return;
        }
        info.sort(Comparator.comparing(o -> (FileTime) o[1]));
        for (Object[] o : info) {
            if (total <= maxBytes) {
                break;
            }
            Path p = (Path) o[0];
            BlobRegionFile f = open.remove(p);
            if (f != null) {
                f.close();
            }
            lastTouch.remove(p);
            Files.deleteIfExists(p);
            total -= (Long) o[2];
        }
    }

    public synchronized void flush() throws IOException {
        for (BlobRegionFile f : open.values()) {
            f.flush();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        IOException first = null;
        for (BlobRegionFile f : open.values()) {
            try {
                f.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        open.clear();
        if (first != null) {
            throw first;
        }
    }

    private BlobRegionFile file(String dimension, int x, int z, boolean create) throws IOException {
        Path p = dimensionDir(dimension).resolve(BlobRegionFile.fileName(x, z));
        BlobRegionFile f = open.get(p);
        if (f != null) {
            return f;
        }
        if (!create && !Files.exists(p)) {
            return null;
        }
        f = BlobRegionFile.open(p);
        open.put(p, f);
        if (open.size() > MAX_OPEN_FILES) {
            Iterator<Map.Entry<Path, BlobRegionFile>> it = open.entrySet().iterator();
            Map.Entry<Path, BlobRegionFile> eldest = it.next();
            it.remove();
            eldest.getValue().close();
        }
        return f;
    }

    private void touch(BlobRegionFile f) {
        long now = System.currentTimeMillis();
        Long last = lastTouch.get(f.path());
        if (last != null && now - last < TOUCH_INTERVAL_MS) {
            return;
        }
        lastTouch.put(f.path(), now);
        try {
            Files.setLastModifiedTime(f.path(), FileTime.fromMillis(now));
        } catch (IOException ignored) {
            // best effort; only used for eviction order
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.delete(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
