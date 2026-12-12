package io.github.usun3n.dcg.fingerprint;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import io.github.usun3n.dcg.net.DcgNetwork;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.versions.forge.ForgeVersion;

/**
 * Worldgen fingerprint (spec §3.1). Computed by the server and by each worker with the same code;
 * compared per component so a mismatch can be explained.
 *
 * <p>Note: Forge patches {@code Biome.DIRECT_CODEC} and {@code Structure} codecs to encode the
 * <em>original</em> (unmodified) info, so BiomeModifier / StructureModifier results are hashed
 * separately from the modified values.
 */
public final class Fingerprint {
    private Fingerprint() {
    }

    /** Worldgen registries hashed element by element (created lazily: needs a bootstrapped game). */
    static Set<ResourceKey<? extends Registry<?>>> worldgenRegistries() {
        return Set.of(
                Registries.NOISE_SETTINGS, Registries.DENSITY_FUNCTION, Registries.NOISE, Registries.CONFIGURED_CARVER,
                Registries.CONFIGURED_FEATURE, Registries.PLACED_FEATURE, Registries.STRUCTURE, Registries.STRUCTURE_SET,
                Registries.TEMPLATE_POOL, Registries.PROCESSOR_LIST, Registries.BIOME,
                Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST, Registries.DIMENSION_TYPE);
    }

    /**
     * Component name → hex hash. Mod versions are listed one per mod as {@code mod/<id>} so the
     * server can compare only the mods that matter (config {@code worldgenMods}).
     */
    public static Map<String, String> compute(MinecraftServer server, String bundleHash) {
        TreeMap<String, String> out = new TreeMap<>();
        out.put("version", sha(SharedConstants.getCurrentVersion().getName() + "|"
                + SharedConstants.getCurrentVersion().getDataVersion().getVersion() + "|"
                + ForgeVersion.getVersion() + "|" + DcgNetwork.PROTOCOL));
        out.put("seed", sha(Long.toString(server.getWorldData().worldGenOptions().seed())));
        out.put("bundle", bundleHash == null ? "" : bundleHash);

        RegistryAccess access = server.registryAccess();
        DynamicOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, access);

        for (ServerLevel level : server.getAllLevels()) {
            ChunkGenerator generator = level.getChunkSource().getGenerator();
            out.put("generator/" + level.dimension().location(), sha(encode(ChunkGenerator.CODEC, generator, ops)));
        }

        Set<ResourceKey<? extends Registry<?>>> worldgen = worldgenRegistries();
        for (RegistryDataLoader.RegistryData<?> data : RegistryDataLoader.WORLDGEN_REGISTRIES) {
            if (worldgen.contains(data.key())) {
                out.put("registry/" + data.key().location(), hashRegistry(access, data, ops));
            }
        }

        Registry<Biome> biomes = access.registryOrThrow(Registries.BIOME);
        StringBuilder modified = new StringBuilder();
        for (ResourceLocation id : sorted(biomes.keySet())) {
            Biome b = biomes.get(id);
            var info = b.modifiableBiomeInfo().get();
            modified.append(id).append('=')
                    .append(encodeNormalized(BiomeGenerationSettings.CODEC.codec(), info.generationSettings(), ops)).append('|')
                    .append(encodeNormalized(MobSpawnSettings.CODEC.codec(), info.mobSpawnSettings(), ops)).append('\n');
        }
        out.put("biome_modified", sha(modified.toString()));

        Registry<Structure> structures = access.registryOrThrow(Registries.STRUCTURE);
        StringBuilder smod = new StringBuilder();
        for (ResourceLocation id : sorted(structures.keySet())) {
            Structure s = structures.get(id);
            smod.append(id).append('=').append(encodeNormalized(Structure.StructureSettings.CODEC.codec(),
                    s.modifiableStructureInfo().get().structureSettings(), ops)).append('\n');
        }
        out.put("structure_modified", sha(smod.toString()));

        ModList.get().getMods().forEach(m -> out.put("mod/" + m.getModId(), m.getVersion().toString()));
        return out;
    }

    public static String overall(Map<String, String> components) {
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(components).forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        return sha(sb.toString());
    }

    /**
     * Components that differ between server and worker. Mods: only {@code relevantMods} are compared
     * (all server mods when empty); a mod present on the worker but not the server is ignored.
     */
    public static List<String> mismatches(Map<String, String> server, Map<String, String> worker, List<String> relevantMods) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : server.entrySet()) {
            String key = e.getKey();
            if (key.startsWith("mod/")) {
                String id = key.substring(4);
                if (!relevantMods.isEmpty() && !relevantMods.contains(id)) {
                    continue;
                }
                if (id.equals("minecraft") || id.equals("forge")) {
                    continue; // covered by "version"
                }
            }
            if (!e.getValue().equals(worker.get(key))) {
                out.add(key);
            }
        }
        for (String key : worker.keySet()) {
            if (!key.startsWith("mod/") && !server.containsKey(key)) {
                out.add(key);
            }
        }
        return out;
    }

    private static <T> String hashRegistry(RegistryAccess access, RegistryDataLoader.RegistryData<T> data,
                                           DynamicOps<JsonElement> ops) {
        Registry<T> registry = access.registryOrThrow(data.key());
        StringBuilder sb = new StringBuilder();
        for (ResourceLocation id : sorted(registry.keySet())) {
            sb.append(id).append('=').append(encode(data.elementCodec(), registry.get(id), ops)).append('\n');
        }
        return sha(sb.toString());
    }

    private static <T> String encode(Codec<T> codec, T value, DynamicOps<JsonElement> ops) {
        try {
            return codec.encodeStart(ops, value)
                    .map(Fingerprint::canonical)
                    .result()
                    .orElse("unencodable:" + value.getClass().getName());
        } catch (RuntimeException e) {
            return "error:" + e.getClass().getName();
        }
    }

    private static <T> String encodeNormalized(Codec<T> codec, T value, DynamicOps<JsonElement> ops) {
        try {
            return codec.encodeStart(ops, value)
                    .map(Fingerprint::canonicalNormalizedModifiers)
                    .result()
                    .orElse("unencodable:" + value.getClass().getName());
        } catch (RuntimeException e) {
            return "error:" + e.getClass().getName();
        }
    }

    /**
     * Canonical JSON for Forge-modified biome/structure info: Forge/mod biome modifiers may append
     * features, carvers, or mob spawners in non-deterministic registry/HashMap order across JVMs.
     * Sort the elements within each inner list while preserving outer {@code features} decoration
     * step positions (0..10).
     */
    static String canonicalNormalizedModifiers(JsonElement e) {
        StringBuilder sb = new StringBuilder();
        canonicalNormalized(e, null, sb);
        return sb.toString();
    }

    private static void canonicalNormalized(JsonElement e, String parentKey, StringBuilder sb) {
        if (e == null || e.isJsonNull()) {
            sb.append("null");
        } else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            sb.append('{');
            boolean first = true;
            for (String k : new java.util.TreeSet<>(o.keySet())) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"').append(k).append("\":");
                canonicalNormalized(o.get(k), k, sb);
            }
            sb.append('}');
        } else if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            if ("features".equals(parentKey)) {
                // Keep outer decoration step indices in order; sort each step's inner feature array.
                sb.append('[');
                for (int i = 0; i < a.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    canonicalNormalized(a.get(i), "features_step", sb);
                }
                sb.append(']');
            } else {
                List<String> items = new ArrayList<>(a.size());
                for (int i = 0; i < a.size(); i++) {
                    StringBuilder item = new StringBuilder();
                    canonicalNormalized(a.get(i), null, item);
                    items.add(item.toString());
                }
                items.sort(null);
                sb.append('[');
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(items.get(i));
                }
                sb.append(']');
            }
        } else {
            sb.append(e);
        }
    }

    /** JSON with object keys sorted recursively. */
    static String canonical(JsonElement e) {
        StringBuilder sb = new StringBuilder();
        canonical(e, sb);
        return sb.toString();
    }

    private static void canonical(JsonElement e, StringBuilder sb) {
        if (e == null || e.isJsonNull()) {
            sb.append("null");
        } else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            sb.append('{');
            boolean first = true;
            for (String k : new java.util.TreeSet<>(o.keySet())) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"').append(k).append("\":");
                canonical(o.get(k), sb);
            }
            sb.append('}');
        } else if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            sb.append('[');
            for (int i = 0; i < a.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                canonical(a.get(i), sb);
            }
            sb.append(']');
        } else {
            sb.append(e);
        }
    }

    private static List<ResourceLocation> sorted(Set<ResourceLocation> ids) {
        List<ResourceLocation> l = new ArrayList<>(ids);
        l.sort(null);
        return l;
    }

    public static String sha(String s) {
        return sha(s.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
