package io.github.usun3n.dcm;

import net.minecraftforge.fml.loading.FMLEnvironment;

/**
 * Which role this JVM plays (spec §1.3, §3.3).
 *
 * <ul>
 *   <li>{@link #SERVER}: the authoritative dedicated server.</li>
 *   <li>{@link #CLIENT}: a player's game client. Relays tasks to its worker.</li>
 *   <li>{@link #WORKER}: a headless Forge dedicated server launched by the client with
 *       {@code -Ddcm.mode=worker}. Generates chunks only; accepts no players.</li>
 * </ul>
 */
public enum DcmMode {
    SERVER,
    CLIENT,
    WORKER;

    public static final String MODE_PROPERTY = "dcm.mode";

    private static DcmMode current;

    public static DcmMode current() {
        DcmMode mode = current;
        if (mode == null) {
            mode = detect();
            current = mode;
        }
        return mode;
    }

    private static DcmMode detect() {
        if ("worker".equalsIgnoreCase(System.getProperty(MODE_PROPERTY))) {
            return WORKER;
        }
        return FMLEnvironment.dist.isClient() ? CLIENT : SERVER;
    }
}
