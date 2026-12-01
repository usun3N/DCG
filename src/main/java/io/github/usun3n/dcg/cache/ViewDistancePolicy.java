package io.github.usun3n.dcg.cache;

import io.github.usun3n.dcg.DcgMode;
import io.github.usun3n.dcg.config.DcgServerConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * Server-side load range for feature A (spec §4.3): the ChunkMap only tracks/loads
 * "simulation distance + 1"; everything further out is served from blobs.
 *
 * <p>The view distance sent to clients ({@code PlayerList.getViewDistance()}) is not changed.
 */
public final class ViewDistancePolicy {
    /** Master switch for the clamp (in addition to {@code cache.enabled}). */
    public static final boolean ENABLED = true;

    private ViewDistancePolicy() {
    }

    public static int effectiveViewDistance(int requested) {
        if (!ENABLED || DcgMode.current() != DcgMode.SERVER) {
            return requested;
        }
        if (!DcgServerConfig.SPEC.isLoaded() || !DcgServerConfig.CACHE_ENABLED.get()) {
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
