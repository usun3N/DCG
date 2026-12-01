package io.github.usun3n.dcm.cache;

import io.github.usun3n.dcm.DcmMode;
import io.github.usun3n.dcm.config.DcmServerConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * Server-side load range for feature A (spec §4.3): the ChunkMap only tracks/loads
 * "simulation distance + 1"; everything further out is served from blobs.
 *
 * <p>The view distance sent to clients ({@code PlayerList.getViewDistance()}) is not changed.
 */
public final class ViewDistancePolicy {
    /**
     * Kept off until the blob streamer (M1) is in place; otherwise players would simply see less.
     */
    public static final boolean ENABLED = false;

    private ViewDistancePolicy() {
    }

    public static int effectiveViewDistance(int requested) {
        if (!ENABLED || DcmMode.current() != DcmMode.SERVER) {
            return requested;
        }
        if (!DcmServerConfig.SPEC.isLoaded() || !DcmServerConfig.CACHE_ENABLED.get()) {
            return requested;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null || server.getPlayerList() == null) {
            return requested;
        }
        return clamp(requested, server.getPlayerList().getSimulationDistance());
    }

    static int clamp(int requested, int simulationDistance) {
        return Math.min(requested, Math.max(2, simulationDistance + 1));
    }
}
