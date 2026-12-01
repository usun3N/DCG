package io.github.usun3n.dcg.task;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

/**
 * "Does this chunk exist on disk (at any status)?" for scheduling (spec §5.1).
 *
 * <p>Region file headers are read directly (4 KiB each) and cached for a while; positions known to
 * have been saved, injected or loaded since are added on top, so a pending write that has not reached
 * the region file yet is still seen. False negatives are harmless: injection re-checks the disk.
 */
public final class GeneratedIndex {
    private static final long HEADER_TTL_MS = 30_000;

    private final MinecraftServer server;
    private final Map<ResourceKey<Level>, PerDimension> dims = new HashMap<>();

    private static final class PerDimension {
        final Path regionDir;
        final Long2ObjectOpenHashMap<BitSet> headers = new Long2ObjectOpenHashMap<>();
        final Long2LongOpenHashMap headerTime = new Long2LongOpenHashMap();
        final LongOpenHashSet known = new LongOpenHashSet();

        PerDimension(Path regionDir) {
            this.regionDir = regionDir;
        }
    }

    public GeneratedIndex(MinecraftServer server) {
        this.server = server;
    }

    private PerDimension dim(ResourceKey<Level> key) {
        return dims.computeIfAbsent(key, k -> new PerDimension(
                DimensionType.getStorageFolder(k, server.getWorldPath(LevelResource.ROOT)).resolve("region")));
    }

    public synchronized void markPresent(ResourceKey<Level> dimension, long pos) {
        dim(dimension).known.add(pos);
    }

    public synchronized boolean exists(ResourceKey<Level> dimension, int x, int z) {
        PerDimension d = dim(dimension);
        if (d.known.contains(ChunkPos.asLong(x, z))) {
            return true;
        }
        int rx = x >> 5;
        int rz = z >> 5;
        long rkey = ChunkPos.asLong(rx, rz);
        long now = System.currentTimeMillis();
        BitSet bits = d.headers.get(rkey);
        if (bits == null || now - d.headerTime.get(rkey) > HEADER_TTL_MS) {
            bits = readHeader(d.regionDir.resolve("r." + rx + "." + rz + ".mca"));
            d.headers.put(rkey, bits);
            d.headerTime.put(rkey, now);
        }
        return bits.get((x & 31) + (z & 31) * 32);
    }

    static BitSet readHeader(Path file) {
        BitSet bits = new BitSet(1024);
        if (!Files.exists(file)) {
            return bits;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            if (raf.length() < 4096) {
                return bits;
            }
            byte[] header = new byte[4096];
            raf.readFully(header);
            for (int i = 0; i < 1024; i++) {
                int off = i * 4;
                int v = ((header[off] & 0xFF) << 24) | ((header[off + 1] & 0xFF) << 16)
                        | ((header[off + 2] & 0xFF) << 8) | (header[off + 3] & 0xFF);
                if (v != 0) {
                    bits.set(i);
                }
            }
        } catch (IOException ignored) {
            // treat as unknown/absent; injection re-checks
        }
        return bits;
    }
}
