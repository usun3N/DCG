package io.github.usun3n.dcg;

import net.minecraftforge.fml.loading.FMLEnvironment;

/**
 * Which role this JVM plays (spec §1.3, §3.3).
 *
 * <ul>
 *   <li>{@link #SERVER}: the authoritative dedicated server.</li>
 *   <li>{@link #CLIENT}: a player's game client. Relays tasks to its worker.</li>
 *   <li>{@link #WORKER}: a headless Forge dedicated server launched by the client with
 *       {@code -Ddcg.mode=worker}. Generates chunks only; accepts no players.</li>
 * </ul>
 */
public enum DcgMode {
    SERVER,
    CLIENT,
    WORKER;

    public static final String MODE_PROPERTY = "dcg.mode";

    private static DcgMode current;

    public static DcgMode current() {
        DcgMode mode = current;
        if (mode == null) {
            mode = detect();
            current = mode;
        }
        return mode;
    }

    private static DcgMode detect() {
        if ("worker".equalsIgnoreCase(System.getProperty(MODE_PROPERTY))) {
            return WORKER;
        }
        return FMLEnvironment.dist.isClient() ? CLIENT : SERVER;
    }
}
