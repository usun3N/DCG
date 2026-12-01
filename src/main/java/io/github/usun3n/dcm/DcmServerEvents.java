package io.github.usun3n.dcm;

import io.github.usun3n.dcm.cache.ServerBlobService;
import io.github.usun3n.dcm.command.DcmCommands;
import io.github.usun3n.dcm.finalize.FinalizeGate;
import io.github.usun3n.dcm.server.DcmServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.ChunkDataEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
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
        if (active()) {
            // Server configs are loaded by Forge right before this event; levels are created after it.
            FinalizeGate.reset();
            DcmServer.start(event.getServer());
        }
    }

    @SubscribeEvent
    public void onStarted(ServerStartedEvent event) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null) {
            dcm.onStarted();
        }
    }

    @SubscribeEvent
    public void onStopped(ServerStoppedEvent event) {
        if (active()) {
            DcmServer.stop();
        }
    }

    @SubscribeEvent
    public void onTick(TickEvent.ServerTickEvent event) {
        if (!active()) {
            return;
        }
        if (event.phase == TickEvent.Phase.START) {
            FinalizeGate.onTickStart();
            return;
        }
        DcmServer dcm = DcmServer.get();
        if (dcm != null) {
            dcm.tick();
        }
        FinalizeGate.onTickEnd();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onChunkSave(ChunkDataEvent.Save event) {
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return;
        }
        ServerBlobService blobs = ServerBlobService.get();
        if (blobs != null) {
            blobs.onChunkSaved(level, event.getChunk());
        }
        DcmServer dcm = DcmServer.get();
        if (dcm != null) {
            dcm.generated().markPresent(level.dimension(), event.getChunk().getPos().toLong());
        }
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null && event.getEntity() instanceof ServerPlayer player) {
            dcm.onPlayerJoin(player);
        }
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null && event.getEntity() instanceof ServerPlayer player) {
            dcm.onPlayerLeave(player);
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        if (active()) {
            DcmCommands.register(event.getDispatcher());
        }
    }
}
