package io.github.usun3n.dcm.mixin;

import io.github.usun3n.dcm.server.DcmServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Server-side ChunkMap hooks:
 * <ul>
 *   <li>Keep chunks that leave vanilla tracking visible when they are still in a player's stream
 *       range (spec §4.3): the forget packet is suppressed.</li>
 *   <li>Report every new ChunkHolder, which revokes leases that lock that chunk (spec §3.4).</li>
 * </ul>
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapTrackingMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Redirect(method = "updateChunkTracking",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;untrackChunk(Lnet/minecraft/world/level/ChunkPos;)V"))
    private void dcm$maybeKeepChunk(ServerPlayer player, ChunkPos pos) {
        DcmServer dcm = DcmServer.get();
        if (dcm != null && dcm.streamer() != null && dcm.streamer().onVanillaUntrack(player, pos)) {
            return;
        }
        player.untrackChunk(pos);
    }

    /**
     * Whether {@code updateChunkScheduling} was entered without a holder. Recorded at HEAD because the
     * method reassigns its holder parameter, so at RETURN the argument no longer shows the original
     * value. Server thread only, not re-entrant.
     */
    @org.spongepowered.asm.mixin.Unique
    private boolean dcm$enteredWithoutHolder;

    @Inject(method = "updateChunkScheduling", at = @At("HEAD"))
    private void dcm$beforeScheduling(long pos, int newLevel, @Nullable ChunkHolder holder, int oldLevel,
                                      CallbackInfoReturnable<ChunkHolder> cir) {
        dcm$enteredWithoutHolder = holder == null;
    }

    @Inject(method = "updateChunkScheduling", at = @At("RETURN"))
    private void dcm$onHolder(long pos, int newLevel, @Nullable ChunkHolder holder, int oldLevel,
                              CallbackInfoReturnable<ChunkHolder> cir) {
        if (dcm$enteredWithoutHolder && cir.getReturnValue() != null) {
            dcm$enteredWithoutHolder = false;
            DcmServer dcm = DcmServer.get();
            if (dcm != null) {
                dcm.onHolderCreated(level, pos);
            }
        }
    }
}
