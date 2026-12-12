package io.github.usun3n.dcg.task;

import io.github.usun3n.dcg.cache.Digest128;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

/**
 * Structural validation (spec §9.1) and the normalized digest (spec §9.2) of a serialized chunk.
 *
 * <p>Palettes are expanded before hashing, so two chunks with the same content but differently
 * ordered palettes hash the same. Light, timestamps and entity UUIDs are excluded.
 */
public final class ChunkNbtInspector {
    public static final int BLOCKS_PER_SECTION = 4096;
    public static final int BIOMES_PER_SECTION = 64;

    public static final class InvalidChunkException extends Exception {
        public InvalidChunkException(String message) {
            super(message);
        }
    }

    /**
     * @param minSection          lowest section Y (inclusive)
     * @param maxSection          highest section Y (exclusive)
     * @param allowedStatuses     e.g. {@code minecraft:carvers}
     * @param includeDecoration   hash block entities, ticks and entities (pregen results)
     */
    public record Expectation(int minSection, int maxSection, int dataVersion, Set<String> allowedStatuses,
                              Predicate<String> blockExists, Predicate<String> biomeExists,
                              Predicate<String> entityAllowed, boolean includeDecoration) {
    }

    private ChunkNbtInspector() {
    }

    public static Digest128 inspect(int chunkX, int chunkZ, CompoundTag tag, Expectation e) throws InvalidChunkException {
        if (tag.getInt("xPos") != chunkX || tag.getInt("zPos") != chunkZ) {
            throw new InvalidChunkException("position " + tag.getInt("xPos") + "," + tag.getInt("zPos")
                    + " != " + chunkX + "," + chunkZ);
        }
        if (tag.getInt("DataVersion") != e.dataVersion()) {
            throw new InvalidChunkException("DataVersion " + tag.getInt("DataVersion"));
        }
        String status = tag.getString("Status");
        if (!e.allowedStatuses().contains(status)) {
            throw new InvalidChunkException("status " + status);
        }
        if (tag.getInt("yPos") != e.minSection()) {
            throw new InvalidChunkException("yPos " + tag.getInt("yPos"));
        }

        MessageDigest md = sha256();
        ByteBuffer packBuf = ByteBuffer.allocate(BLOCKS_PER_SECTION * 8);
        ListTag sections = tag.getList("sections", Tag.TAG_COMPOUND);
        List<CompoundTag> sorted = new ArrayList<>();
        for (int i = 0; i < sections.size(); i++) {
            sorted.add(sections.getCompound(i));
        }
        sorted.sort((a, b) -> Byte.compare(a.getByte("Y"), b.getByte("Y")));
        int previous = Integer.MIN_VALUE;
        for (CompoundTag s : sorted) {
            int y = s.getByte("Y");
            if (y == previous) {
                throw new InvalidChunkException("duplicate section " + y);
            }
            previous = y;
            // Light-only sections may exist one below/above the build range.
            boolean inRange = y >= e.minSection() && y < e.maxSection();
            if (!inRange) {
                if (y < e.minSection() - 1 || y > e.maxSection() || s.contains("block_states") || s.contains("biomes")) {
                    throw new InvalidChunkException("section Y " + y + " out of range");
                }
                continue;
            }
            md.update(intBytes(y));
            if (s.contains("block_states", Tag.TAG_COMPOUND)) {
                hashBlocks(s.getCompound("block_states"), e, md, packBuf, y);
            } else {
                md.update((byte) 0);
            }
            if (s.contains("biomes", Tag.TAG_COMPOUND)) {
                hashBiomes(s.getCompound("biomes"), e, md, packBuf, y);
            } else {
                md.update((byte) 0);
            }
        }

        CompoundTag heightmaps = tag.getCompound("Heightmaps");
        for (String key : new TreeSet<>(heightmaps.getAllKeys())) {
            if (!e.includeDecoration() && !key.endsWith("_WG")) {
                continue;
            }
            md.update(key.getBytes(StandardCharsets.UTF_8));
            hashLongs(md, heightmaps.getLongArray(key));
        }
        CompoundTag carving = tag.getCompound("CarvingMasks");
        for (String key : new TreeSet<>(carving.getAllKeys())) {
            md.update(key.getBytes(StandardCharsets.UTF_8));
            hashLongs(md, carving.getLongArray(key));
        }
        ListTag post = tag.getList("PostProcessing", Tag.TAG_LIST);
        for (int i = 0; i < post.size(); i++) {
            ListTag inner = post.getList(i);
            short[] values = new short[inner.size()];
            for (int k = 0; k < values.length; k++) {
                values[k] = inner.getShort(k);
            }
            java.util.Arrays.sort(values);
            md.update(intBytes(i));
            for (short v : values) {
                md.update((byte) (v >> 8));
                md.update((byte) v);
            }
        }
        md.update(canonical(tag.getCompound("structures")).getBytes(StandardCharsets.UTF_8));

        if (e.includeDecoration()) {
            hashSortedList(md, tag.getList("block_entities", Tag.TAG_COMPOUND));
            hashSortedList(md, tag.getList("block_ticks", Tag.TAG_COMPOUND));
            hashSortedList(md, tag.getList("fluid_ticks", Tag.TAG_COMPOUND));
            ListTag entities = tag.getList("entities", Tag.TAG_COMPOUND);
            for (int i = 0; i < entities.size(); i++) {
                String id = entities.getCompound(i).getString("id");
                if (!e.entityAllowed().test(id)) {
                    throw new InvalidChunkException("entity " + id + " not allowed");
                }
            }
            // Entities spawned by structures get random UUIDs and random spawn bonuses even in vanilla:
            // compare only what was spawned where.
            List<String> keys = new ArrayList<>();
            for (int i = 0; i < entities.size(); i++) {
                CompoundTag c = entities.getCompound(i);
                ListTag pos = c.getList("Pos", Tag.TAG_DOUBLE);
                keys.add(c.getString("id") + "@" + (pos.size() == 3
                        ? (int) Math.floor(pos.getDouble(0)) + "," + (int) Math.floor(pos.getDouble(1)) + ","
                        + (int) Math.floor(pos.getDouble(2)) : "?"));
            }
            keys.sort(null);
            md.update(String.join("\n", keys).getBytes(StandardCharsets.UTF_8));
        } else {
            // B1 (CARVERS) must not carry block entities, entities, or scheduled ticks.
            for (String forbidden : new String[] {"block_entities", "entities", "block_ticks", "fluid_ticks"}) {
                if (!tag.getList(forbidden, Tag.TAG_COMPOUND).isEmpty()) {
                    throw new InvalidChunkException("unexpected " + forbidden + " in non-decorated chunk");
                }
            }
        }
        ByteBuffer d = ByteBuffer.wrap(md.digest());
        return new Digest128(d.getLong(), d.getLong());
    }

    // ------------------------------------------------------------------ sections

    private static void hashBlocks(CompoundTag states, Expectation e, MessageDigest md, ByteBuffer packBuf, int y)
            throws InvalidChunkException {
        ListTag palette = states.getList("palette", Tag.TAG_COMPOUND);
        int n = palette.size();
        if (n == 0) {
            throw new InvalidChunkException("empty block palette in section " + y);
        }
        long[] keys = new long[n];
        for (int i = 0; i < n; i++) {
            CompoundTag entry = palette.getCompound(i);
            String name = entry.getString("Name");
            if (!e.blockExists().test(name)) {
                throw new InvalidChunkException("unknown block " + name);
            }
            keys[i] = fnv(name + canonical(entry.getCompound("Properties")));
        }
        int bits = blockBits(n);
        long[] data = states.getLongArray("data");
        hashPacked(md, packBuf, keys, data, bits, BLOCKS_PER_SECTION, "blocks", y);
    }

    private static void hashBiomes(CompoundTag biomes, Expectation e, MessageDigest md, ByteBuffer packBuf, int y)
            throws InvalidChunkException {
        ListTag palette = biomes.getList("palette", Tag.TAG_STRING);
        int n = palette.size();
        if (n == 0) {
            throw new InvalidChunkException("empty biome palette in section " + y);
        }
        long[] keys = new long[n];
        for (int i = 0; i < n; i++) {
            String id = palette.getString(i);
            if (!e.biomeExists().test(id)) {
                throw new InvalidChunkException("unknown biome " + id);
            }
            keys[i] = fnv(id);
        }
        int bits = ceilLog2(n);
        hashPacked(md, packBuf, keys, biomes.getLongArray("data"), bits, BIOMES_PER_SECTION, "biomes", y);
    }

    /** Bits per entry used by vanilla when serializing block states with a palette of {@code n}. */
    static int blockBits(int n) {
        int i = ceilLog2(n);
        if (i == 0) {
            return 0;
        }
        return i <= 4 ? 4 : i;
    }

    static int ceilLog2(int n) {
        return n <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(n - 1);
    }

    private static void hashPacked(MessageDigest md, ByteBuffer buf, long[] keys, long[] data, int bits, int count,
                                   String what, int y) throws InvalidChunkException {
        buf.clear();
        if (bits == 0) {
            if (keys.length != 1) {
                throw new InvalidChunkException(what + " palette without data in section " + y);
            }
            for (int i = 0; i < count; i++) {
                buf.putLong(keys[0]);
            }
        } else {
            int perLong = 64 / bits;
            int expected = (count + perLong - 1) / perLong;
            if (data.length != expected) {
                throw new InvalidChunkException(what + " data length " + data.length + " != " + expected + " in section " + y);
            }
            long mask = (1L << bits) - 1;
            for (int i = 0; i < count; i++) {
                long word = data[i / perLong];
                int index = (int) ((word >>> ((i % perLong) * bits)) & mask);
                if (index >= keys.length) {
                    throw new InvalidChunkException(what + " palette index " + index + " >= " + keys.length + " in section " + y);
                }
                buf.putLong(keys[index]);
            }
        }
        md.update(buf.array(), 0, count * 8);
    }

    // ------------------------------------------------------------------ helpers

    private static void hashSortedList(MessageDigest md, ListTag list) {
        List<String> items = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            items.add(canonical(list.getCompound(i)));
        }
        items.sort(null);
        md.update(intBytes(items.size()));
        for (String s : items) {
            md.update(s.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
        }
    }

    /** NBT text with compound keys sorted (SNBT of primitives as-is). */
    public static String canonical(Tag tag) {
        StringBuilder sb = new StringBuilder();
        canonical(tag, sb);
        return sb.toString();
    }

    private static void canonical(Tag tag, StringBuilder sb) {
        if (tag instanceof CompoundTag c) {
            sb.append('{');
            boolean first = true;
            for (String k : new TreeSet<>(c.getAllKeys())) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(k).append(':');
                canonical(c.get(k), sb);
            }
            sb.append('}');
        } else if (tag instanceof ListTag l) {
            sb.append('[');
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                canonical(l.get(i), sb);
            }
            sb.append(']');
        } else if (tag instanceof CollectionTag<?>) {
            sb.append(tag.getAsString());
        } else {
            sb.append(tag);
        }
    }

    private static void hashLongs(MessageDigest md, long[] a) {
        ByteBuffer buf = ByteBuffer.allocate(4 + a.length * 8);
        buf.putInt(a.length);
        for (long v : a) {
            buf.putLong(v);
        }
        md.update(buf.array());
    }

    private static byte[] intBytes(int v) {
        return new byte[] {(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    static long fnv(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xFF;
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
