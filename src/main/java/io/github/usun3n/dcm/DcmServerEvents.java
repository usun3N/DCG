package io.github.usun3n.dcm;

import io.github.usun3n.dcm.cache.ServerBlobService;
import io.github.usun3n.dcm.command.DcmCommands;
import io.github.usun3n.dcm.config.DcmServerConfig;
import java.io.IOException;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.level.ChunkDataEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * Forge-bus hooks for the authoritative server. Inactive in client (integrated server)
 * and worker mode.
 */
public final class DcmServerEvents {

    private static boolean active() {
        return DcmMode.current() == DcmMode.SERVER;
    }

    @SubscribeEvent
    public void onAboutToStart(ServerAboutToStartEvent event) {
        if (!active()) {
            return;
        }
        // Server configs are loaded by Forge right before this event, and levels are created after it.
        if (DcmServerConfig.CACHE_ENABLED.get()) {
            try {
                ServerBlobService.start(event.getServer());
            } catch (IOException e) {
                DcmMod.LOGGER.error("[DCM] could not open blob store; feature A disabled", e);
            }
        }
    }

    @SubscribeEvent
    public void onStopped(ServerStoppedEvent event) {
        ServerBlobService.stop();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onChunkSave(ChunkDataEvent.Save event) {
        ServerBlobService blobs = ServerBlobService.get();
        if (blobs != null && event.getLevel() instanceof ServerLevel level) {
            blobs.onChunkSaved(level, event.getChunk());
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        DcmCommands.register(event.getDispatcher());
    }
}
