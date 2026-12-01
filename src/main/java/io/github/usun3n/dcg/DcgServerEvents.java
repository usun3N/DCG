package io.github.usun3n.dcg;

import io.github.usun3n.dcg.cache.ServerBlobService;
import io.github.usun3n.dcg.command.DcgCommands;
import io.github.usun3n.dcg.finalize.FinalizeGate;
import io.github.usun3n.dcg.server.DcgServer;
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
public final class DcgServerEvents {

    private static boolean active() {
        return DcgMode.current() == DcgMode.SERVER;
    }

    @SubscribeEvent
    public void onAboutToStart(ServerAboutToStartEvent event) {
        if (active()) {
            // Server configs are loaded by Forge right before this event; levels are created after it.
            FinalizeGate.reset();
            DcgServer.start(event.getServer());
        }
    }

    @SubscribeEvent
    public void onStarted(ServerStartedEvent event) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null) {
            dcg.onStarted();
        }
    }

    @SubscribeEvent
    public void onStopped(ServerStoppedEvent event) {
        if (active()) {
            DcgServer.stop();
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
        DcgServer dcg = DcgServer.get();
        if (dcg != null) {
            dcg.tick();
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
        DcgServer dcg = DcgServer.get();
        if (dcg != null) {
            dcg.generated().markPresent(level.dimension(), event.getChunk().getPos().toLong());
        }
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null && event.getEntity() instanceof ServerPlayer player) {
            dcg.onPlayerJoin(player);
        }
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null && event.getEntity() instanceof ServerPlayer player) {
            dcg.onPlayerLeave(player);
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        if (active()) {
            DcgCommands.register(event.getDispatcher());
        }
    }
}
