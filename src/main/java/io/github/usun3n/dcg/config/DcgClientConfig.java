package io.github.usun3n.dcg.config;

import net.minecraftforge.common.ForgeConfigSpec;

/**
 * Client config: {@code config/dcg-client.toml} (spec §3.6).
 */
public final class DcgClientConfig {
    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.BooleanValue WORKER_ENABLED;
    /** 0 = auto (logical cores - 2, min 1). */
    public static final ForgeConfigSpec.IntValue WORKER_MAX_THREADS;
    public static final ForgeConfigSpec.IntValue WORKER_FPS_FLOOR;
    public static final ForgeConfigSpec.IntValue WORKER_MEMORY_MB;
    /** Empty = use the Java running the client. */
    public static final ForgeConfigSpec.ConfigValue<String> WORKER_JAVA_PATH;
    public static final ForgeConfigSpec.BooleanValue WORKER_KEEP_WORLD;
    public static final ForgeConfigSpec.ConfigValue<String> WORKER_EXTERNAL_ADDRESS;
    public static final ForgeConfigSpec.ConfigValue<String> WORKER_EXTERNAL_TOKEN;

    /** 0 = auto (half of maxThreads). */
    public static final ForgeConfigSpec.IntValue PREGEN_THREADS;
    public static final ForgeConfigSpec.IntValue PREGEN_IDLE_DELAY_SEC;
    public static final ForgeConfigSpec.BooleanValue PREGEN_ON_BATTERY;

    public static final ForgeConfigSpec.IntValue CACHE_MAX_DISK_GB;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.push("worker");
        WORKER_ENABLED = b.comment("Run a background generation worker while connected.")
                .define("enabled", true);
        WORKER_MAX_THREADS = b.comment("Generation threads. 0 = logical cores - 2 (min 1).")
                .defineInRange("maxThreads", 0, 0, 256);
        WORKER_FPS_FLOOR = b.comment("Stop accepting tasks below this FPS.")
                .defineInRange("fpsFloor", 60, 0, 1000);
        WORKER_MEMORY_MB = b.comment("Worker max heap (-Xmx) in MiB.")
                .defineInRange("memoryMB", 2560, 512, 65_536);
        WORKER_JAVA_PATH = b.comment("Java 17 executable for the worker. Empty = same as the client.")
                .define("javaPath", "");
        WORKER_KEEP_WORLD = b.comment("Keep the worker's scratch world after disconnecting.")
                .define("keepWorld", false);
        WORKER_EXTERNAL_ADDRESS = b.comment("Development: use an already running worker at \"host:port\" instead of launching one.")
                .define("externalAddress", "");
        WORKER_EXTERNAL_TOKEN = b.comment("Development: IPC token of the external worker (-Ddcg.token).")
                .define("externalToken", "");
        b.pop();

        b.push("pregen");
        PREGEN_THREADS = b.comment("Threads for idle pre-generation while playing. 0 = half of maxThreads.")
                .defineInRange("threads", 0, 0, 256);
        PREGEN_IDLE_DELAY_SEC = b.defineInRange("idleDelaySec", 15, 0, 3600);
        PREGEN_ON_BATTERY = b.define("onBattery", false);
        b.pop();

        b.push("cache");
        CACHE_MAX_DISK_GB = b.defineInRange("maxDiskGB", 4, 1, 1024);
        b.pop();

        SPEC = b.build();
    }

    private DcgClientConfig() {
    }
}
