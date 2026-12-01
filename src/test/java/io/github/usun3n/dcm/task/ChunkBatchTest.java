package io.github.usun3n.dcm.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

class ChunkBatchTest {
    @Test
    void roundTripKeepsAbsentEntries() throws IOException {
        CompoundTag a = new CompoundTag();
        a.putString("Status", "minecraft:carvers");
        a.putLongArray("x", new long[] {1, 2, 3});
        byte[] enc = ChunkBatch.encode(List.of(new ChunkBatch.Entry(42L, a), new ChunkBatch.Entry(-7L, null)));
        List<ChunkBatch.Entry> dec = ChunkBatch.decode(enc, 1 << 20);
        assertEquals(2, dec.size());
        assertEquals(42L, dec.get(0).pos());
        assertEquals(a, dec.get(0).data());
        assertEquals(-7L, dec.get(1).pos());
        assertNull(dec.get(1).data());
    }

    @Test
    void enforcesSizeLimit() throws IOException {
        CompoundTag big = new CompoundTag();
        big.putLongArray("x", new long[100_000]);
        byte[] enc = ChunkBatch.encode(List.of(new ChunkBatch.Entry(1L, big)));
        assertThrows(IOException.class, () -> ChunkBatch.decode(enc, 10_000));
    }
}
