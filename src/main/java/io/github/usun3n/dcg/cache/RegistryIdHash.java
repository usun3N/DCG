package io.github.usun3n.dcg.cache;

import io.github.usun3n.dcg.fingerprint.Fingerprint;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Hash of every numeric id a chunk packet (= a blob, spec §4.2) depends on: block-state ids (the
 * section palettes), biome ids (the biome palettes) and block-entity-type ids. In a modpack these
 * change when mods are added, removed or updated, even though the DataVersion stays the same; a
 * blob encoded under other ids would show the wrong blocks or fail to decode.
 *
 * <p>The client never computes this: during a session its ids are the server's (Forge registry
 * sync), so the server's value is sent in {@code Hello} and keys the client cache.
 */
public final class RegistryIdHash {
    private RegistryIdHash() {
    }

    /** Server thread, after registries are loaded (ServerAboutToStart or later). */
    public static String compute(RegistryAccess access) {
        StringBuilder sb = new StringBuilder(1 << 20);
        sb.append("block_state\n");
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            sb.append(Block.BLOCK_STATE_REGISTRY.getId(state)).append('=').append(state).append('\n');
        }
        sb.append("biome\n");
        Registry<Biome> biomes = access.registryOrThrow(Registries.BIOME);
        for (Biome biome : biomes) {
            sb.append(biomes.getId(biome)).append('=').append(biomes.getKey(biome)).append('\n');
        }
        sb.append("block_entity_type\n");
        for (BlockEntityType<?> type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
            sb.append(BuiltInRegistries.BLOCK_ENTITY_TYPE.getId(type)).append('=')
                    .append(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type)).append('\n');
        }
        return Fingerprint.sha(sb.toString());
    }

    /** The store key: what the server's blobs were encoded under. */
    public static String storeKey(int dataVersion, String idHash) {
        return "dv=" + dataVersion + ";ids=" + idHash;
    }

    /** The client cache key: the server store's key plus its epoch (revisions restart with a new epoch). */
    public static String clientKey(String storeKey, String epoch) {
        return storeKey + ";epoch=" + epoch;
    }
}
