package io.github.usun3n.dcm.config;

import java.util.List;
import net.minecraftforge.common.ForgeConfigSpec;

/**
 * Per-world server config: {@code serverconfig/dcm-server.toml} (spec §3.6).
 */
public final class DcmServerConfig {
    public static final ForgeConfigSpec SPEC;

    // general
    public static final ForgeConfigSpec.BooleanValue REQUIRE_CLIENT_MOD;
    public static final ForgeConfigSpec.BooleanValue REQUIRE_FINGERPRINT_MATCH;
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> WORLDGEN_MODS;
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> WORLDGEN_CONFIGS;
    public static final ForgeConfigSpec.IntValue LOOKAHEAD_CHUNKS;
    public static final ForgeConfigSpec.IntValue TILE_SIZE;
    public static final ForgeConfigSpec.IntValue MAX_UPLOAD_PER_CHUNK_KIB;

    // cache (feature A)
    public static final ForgeConfigSpec.BooleanValue CACHE_ENABLED;
    public static final ForgeConfigSpec.IntValue CACHE_STREAM_DISTANCE;
    public static final ForgeConfigSpec.IntValue CACHE_STREAM_BYTES_PER_SEC;
    public static final ForgeConfigSpec.IntValue CACHE_STREAM_REFRESH_SEC;
    public static final ForgeConfigSpec.BooleanValue CACHE_SIM_AREA_SKIP;

    // b1
    public static final ForgeConfigSpec.BooleanValue B1_ENABLED;
    public static final ForgeConfigSpec.IntValue B1_HORIZON_SEC;
    public static final ForgeConfigSpec.IntValue B1_LEASE_MS;
    public static final ForgeConfigSpec.DoubleValue B1_VERIFY_RATE;
    public static final ForgeConfigSpec.IntValue B1_HEDGE_AFTER_MS;

    // pregen (feature P)
    public static final ForgeConfigSpec.BooleanValue PREGEN_ENABLED;
    public static final ForgeConfigSpec.IntValue PREGEN_RADIUS;
    public static final ForgeConfigSpec.ConfigValue<String> PREGEN_CENTER;
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> PREGEN_DIMENSIONS;
    public static final ForgeConfigSpec.IntValue PREGEN_TILE_SIZE;
    public static final ForgeConfigSpec.IntValue PREGEN_LEASE_MS;
    public static final ForgeConfigSpec.DoubleValue PREGEN_CROSS_CHECK_RATE;

    // finalize budget (§6B)
    public static final ForgeConfigSpec.BooleanValue FINALIZE_ENABLED;
    public static final ForgeConfigSpec.IntValue FINALIZE_BUDGET_MS;
    public static final ForgeConfigSpec.IntValue FINALIZE_MIN_BUDGET_MS;
    public static final ForgeConfigSpec.IntValue FINALIZE_MSPT_HIGH;
    public static final ForgeConfigSpec.IntValue FINALIZE_MSPT_LOW;
    public static final ForgeConfigSpec.DoubleValue FINALIZE_PER_PLAYER_SHARE;
    public static final ForgeConfigSpec.DoubleValue FINALIZE_SLOW_SPEED;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.push("general");
        REQUIRE_CLIENT_MOD = b.comment("Reject clients without this mod.")
                .define("requireClientMod", true);
        REQUIRE_FINGERPRINT_MATCH = b.comment("Reject clients whose worldgen fingerprint differs.")
                .define("requireFingerprintMatch", false);
        WORLDGEN_MODS = b.comment("Mod ids included in the fingerprint. Empty = all mods on the server.")
                .defineListAllowEmpty("worldgenMods", List.of(), o -> o instanceof String);
        WORLDGEN_CONFIGS = b.comment("Config files (glob, relative to the server dir) shipped in the worldgen bundle and hashed into the fingerprint.")
                .defineListAllowEmpty("worldgenConfigs", List.of(), o -> o instanceof String);
        LOOKAHEAD_CHUNKS = b.comment("Chunks beyond the stream distance to pre-generate.")
                .defineInRange("lookaheadChunks", 6, 0, 64);
        TILE_SIZE = b.comment("B1 task tile edge, in chunks.")
                .defineInRange("tileSize", 4, 1, 16);
        MAX_UPLOAD_PER_CHUNK_KIB = b.comment("Max accepted upload size per chunk (KiB).")
                .defineInRange("maxUploadPerChunkKiB", 256, 16, 4096);
        b.pop();

        b.push("cache");
        CACHE_ENABLED = b.define("enabled", true);
        CACHE_STREAM_DISTANCE = b.comment("Max distance (chunks) served from blobs.")
                .defineInRange("streamDistance", 24, 2, 64);
        CACHE_STREAM_BYTES_PER_SEC = b.comment("Blob bytes per second per player.")
                .defineInRange("streamBytesPerSec", 2 * 1024 * 1024, 64 * 1024, Integer.MAX_VALUE);
        CACHE_STREAM_REFRESH_SEC = b.comment("Rebuild interval for blobs of chunks that are both loaded and streamed.")
                .defineInRange("streamRefreshSec", 30, 5, 3600);
        CACHE_SIM_AREA_SKIP = b.comment("(v1.1) Skip resending sim-area chunks whose revision the client already has.")
                .define("simAreaSkip", false);
        b.pop();

        b.push("b1");
        B1_ENABLED = b.define("enabled", true);
        B1_HORIZON_SEC = b.defineInRange("horizonSec", 4, 1, 30);
        B1_LEASE_MS = b.defineInRange("leaseMs", 5000, 500, 120_000);
        B1_VERIFY_RATE = b.defineInRange("verifyRate", 0.03, 0.0, 1.0);
        B1_HEDGE_AFTER_MS = b.defineInRange("hedgeAfterMs", 1500, 0, 120_000);
        b.pop();

        b.push("pregen");
        PREGEN_ENABLED = b.define("enabled", true);
        PREGEN_RADIUS = b.comment("Radius in blocks (square).")
                .defineInRange("radius", 10_000, 0, 30_000_000);
        PREGEN_CENTER = b.comment("\"spawn\" or \"<x>,<z>\" in blocks.")
                .define("center", "spawn");
        PREGEN_DIMENSIONS = b.defineListAllowEmpty("dimensions", List.of("minecraft:overworld"), o -> o instanceof String);
        PREGEN_TILE_SIZE = b.comment("Pregen tile edge in chunks. Must be >= 2 for the 4-colour lock scheme.")
                .defineInRange("tileSize", 8, 2, 32);
        PREGEN_LEASE_MS = b.defineInRange("leaseMs", 60_000, 1000, 600_000);
        PREGEN_CROSS_CHECK_RATE = b.defineInRange("crossCheckRate", 0.02, 0.0, 1.0);
        b.pop();

        b.push("finalize");
        FINALIZE_ENABLED = b.define("enabled", true);
        FINALIZE_BUDGET_MS = b.defineInRange("budgetMs", 5, 1, 50);
        FINALIZE_MIN_BUDGET_MS = b.defineInRange("minBudgetMs", 1, 1, 50);
        FINALIZE_MSPT_HIGH = b.defineInRange("msptHigh", 40, 1, 1000);
        FINALIZE_MSPT_LOW = b.defineInRange("msptLow", 30, 1, 1000);
        FINALIZE_PER_PLAYER_SHARE = b.defineInRange("perPlayerShare", 0.5, 0.0, 1.0);
        FINALIZE_SLOW_SPEED = b.comment("Players at or below this speed (m/s) get top priority.")
                .defineInRange("slowSpeed", 6.0, 0.0, 100.0);
        b.pop();

        SPEC = b.build();
    }

    private DcmServerConfig() {
    }
}
