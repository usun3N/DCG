package io.github.usun3n.dcm.task;

import io.github.usun3n.dcm.cache.BlobCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

/**
 * A list of chunks in vanilla serialized form, compressed. Used for task inputs (server state of
 * the output range) and task results (spec §5.3, §6A.3).
 *
 * <p>An entry without data means "this chunk does not exist on the server": the worker must
 * delete its own copy so it regenerates from scratch.
 */
public final class ChunkBatch {
    public record Entry(long pos, @Nullable CompoundTag data) {
    }

    private ChunkBatch() {
    }

    public static byte[] encode(List<Entry> entries) throws IOException {
        ListTag list = new ListTag();
        for (Entry e : entries) {
            CompoundTag c = new CompoundTag();
            c.putLong("p", e.pos());
            if (e.data() != null) {
                c.put("d", e.data());
            }
            list.add(c);
        }
        CompoundTag root = new CompoundTag();
        root.putInt("v", 1);
        root.put("c", list);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 * 1024);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            NbtIo.write(root, out);
        }
        return BlobCodec.compress(bytes.toByteArray());
    }

    /** @param maxRawBytes limit for the decompressed NBT (decompression-bomb guard, spec §9.1) */
    public static List<Entry> decode(byte[] compressed, int maxRawBytes) throws IOException {
        byte[] raw = BlobCodec.decompress(compressed, maxRawBytes);
        CompoundTag root;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            root = NbtIo.read(in, new NbtAccounter(maxRawBytes * 2L));
        } catch (RuntimeException e) {
            throw new IOException("malformed chunk batch", e);
        }
        if (root.getInt("v") != 1) {
            throw new IOException("unsupported chunk batch version " + root.getInt("v"));
        }
        ListTag list = root.getList("c", Tag.TAG_COMPOUND);
        List<Entry> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            CompoundTag c = list.getCompound(i);
            out.add(new Entry(c.getLong("p"), c.contains("d", Tag.TAG_COMPOUND) ? c.getCompound("d") : null));
        }
        return out;
    }
}
