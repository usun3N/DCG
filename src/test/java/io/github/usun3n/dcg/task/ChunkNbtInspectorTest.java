package io.github.usun3n.dcg.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.usun3n.dcg.cache.Digest128;
import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

class ChunkNbtInspectorTest {
    private static final ChunkNbtInspector.Expectation EXPECT = new ChunkNbtInspector.Expectation(
            0, 2, 3465, Set.of("minecraft:carvers"),
            name -> name.equals("minecraft:stone") || name.equals("minecraft:air") || name.equals("minecraft:water"),
            id -> id.equals("minecraft:plains"),
            id -> true, false);

    /** 4-bit packed indices, 16 per long; value at i = f(i). */
    private static long[] pack(int bits, int count, java.util.function.IntUnaryOperator f) {
        int perLong = 64 / bits;
        long[] data = new long[(count + perLong - 1) / perLong];
        for (int i = 0; i < count; i++) {
            data[i / perLong] |= ((long) f.applyAsInt(i)) << ((i % perLong) * bits);
        }
        return data;
    }

    private static CompoundTag state(String name) {
        CompoundTag t = new CompoundTag();
        t.putString("Name", name);
        return t;
    }

    /** Two sections; section 0 alternates stone/air, section 1 is all water. */
    private static CompoundTag chunk(boolean swappedPalette) {
        CompoundTag root = new CompoundTag();
        root.putInt("xPos", 3);
        root.putInt("zPos", -7);
        root.putInt("yPos", 0);
        root.putInt("DataVersion", 3465);
        root.putString("Status", "minecraft:carvers");
        ListTag sections = new ListTag();
        for (int y = 0; y < 2; y++) {
            CompoundTag s = new CompoundTag();
            s.putByte("Y", (byte) y);
            CompoundTag blocks = new CompoundTag();
            ListTag palette = new ListTag();
            if (y == 0) {
                if (!swappedPalette) {
                    palette.add(state("minecraft:stone"));
                    palette.add(state("minecraft:air"));
                    blocks.put("data", new LongArrayTag(pack(4, 4096, i -> i % 3 == 0 ? 0 : 1)));
                } else {
                    palette.add(state("minecraft:air"));
                    palette.add(state("minecraft:stone"));
                    blocks.put("data", new LongArrayTag(pack(4, 4096, i -> i % 3 == 0 ? 1 : 0)));
                }
            } else {
                palette.add(state("minecraft:water"));
            }
            blocks.put("palette", palette);
            s.put("block_states", blocks);
            CompoundTag biomes = new CompoundTag();
            ListTag bp = new ListTag();
            bp.add(StringTag.valueOf("minecraft:plains"));
            biomes.put("palette", bp);
            s.put("biomes", biomes);
            sections.add(s);
        }
        root.put("sections", sections);
        CompoundTag heightmaps = new CompoundTag();
        heightmaps.putLongArray("OCEAN_FLOOR_WG", new long[] {1, 2, 3});
        heightmaps.putLongArray("MOTION_BLOCKING", new long[] {9}); // not hashed for B1
        root.put("Heightmaps", heightmaps);
        return root;
    }

    @Test
    void digestIgnoresPaletteOrder() throws Exception {
        Digest128 a = ChunkNbtInspector.inspect(3, -7, chunk(false), EXPECT);
        Digest128 b = ChunkNbtInspector.inspect(3, -7, chunk(true), EXPECT);
        assertEquals(a, b);
    }

    @Test
    void digestSeesBlockChanges() throws Exception {
        CompoundTag changed = chunk(false);
        CompoundTag blocks = changed.getList("sections", 10).getCompound(0).getCompound("block_states");
        long[] data = blocks.getLongArray("data");
        data[0] ^= 1L; // flip one block
        blocks.putLongArray("data", data);
        assertNotEquals(ChunkNbtInspector.inspect(3, -7, chunk(false), EXPECT), ChunkNbtInspector.inspect(3, -7, changed, EXPECT));
    }

    @Test
    void digestIgnoresNonWorldgenHeightmapsForB1() throws Exception {
        CompoundTag other = chunk(false);
        other.getCompound("Heightmaps").putLongArray("MOTION_BLOCKING", new long[] {42});
        assertEquals(ChunkNbtInspector.inspect(3, -7, chunk(false), EXPECT), ChunkNbtInspector.inspect(3, -7, other, EXPECT));
    }

    @Test
    void rejectsWrongPosition() {
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(4, -7, chunk(false), EXPECT));
    }

    @Test
    void rejectsWrongStatusAndVersion() {
        CompoundTag t = chunk(false);
        t.putString("Status", "minecraft:full");
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, t, EXPECT));
        CompoundTag v = chunk(false);
        v.putInt("DataVersion", 1);
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, v, EXPECT));
    }

    @Test
    void rejectsUnknownBlockAndBiome() {
        CompoundTag t = chunk(false);
        t.getList("sections", 10).getCompound(1).getCompound("block_states").getList("palette", 10)
                .getCompound(0).putString("Name", "evil:block");
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, t, EXPECT));
        CompoundTag b = chunk(false);
        ListTag bp = new ListTag();
        bp.add(StringTag.valueOf("minecraft:nowhere"));
        b.getList("sections", 10).getCompound(0).getCompound("biomes").put("palette", bp);
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, b, EXPECT));
    }

    @Test
    void rejectsPaletteIndexOutOfRangeAndBadLength() {
        CompoundTag t = chunk(false);
        CompoundTag blocks = t.getList("sections", 10).getCompound(0).getCompound("block_states");
        blocks.putLongArray("data", pack(4, 4096, i -> i == 100 ? 5 : 0));
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, t, EXPECT));
        blocks.putLongArray("data", new long[10]);
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, t, EXPECT));
    }

    @Test
    void rejectsSectionOutsideBuildRange() {
        CompoundTag t = chunk(false);
        CompoundTag extra = t.getList("sections", 10).getCompound(1).copy();
        extra.putByte("Y", (byte) 5);
        t.getList("sections", 10).add(extra);
        assertThrows(ChunkNbtInspector.InvalidChunkException.class, () -> ChunkNbtInspector.inspect(3, -7, t, EXPECT));
    }

    @Test
    void rejectsForbiddenDecorationDataInB1() {
        for (String key : new String[] {"block_entities", "entities", "block_ticks", "fluid_ticks"}) {
            CompoundTag t = chunk(false);
            ListTag list = new ListTag();
            CompoundTag item = new CompoundTag();
            item.putString("id", "minecraft:command_block");
            list.add(item);
            t.put(key, list);
            assertThrows(ChunkNbtInspector.InvalidChunkException.class,
                    () -> ChunkNbtInspector.inspect(3, -7, t, EXPECT), key);
        }
    }

    @Test
    void bitsMatchVanillaSerialization() {
        assertEquals(0, ChunkNbtInspector.blockBits(1));
        assertEquals(4, ChunkNbtInspector.blockBits(2));
        assertEquals(4, ChunkNbtInspector.blockBits(16));
        assertEquals(5, ChunkNbtInspector.blockBits(17));
        assertEquals(9, ChunkNbtInspector.blockBits(300));
        assertEquals(0, ChunkNbtInspector.ceilLog2(1));
        assertEquals(1, ChunkNbtInspector.ceilLog2(2));
        assertEquals(2, ChunkNbtInspector.ceilLog2(3));
    }
}
