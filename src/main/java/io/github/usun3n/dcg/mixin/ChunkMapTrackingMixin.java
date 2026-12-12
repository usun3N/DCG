package io.github.usun3n.dcg.mixin;

import io.github.usun3n.dcg.server.DcgServer;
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
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;untrackChunk(Lnet/minecraft/world/level/ChunkPos;)V"),
            require = 0)
    private void dcg$maybeKeepChunk(ServerPlayer player, ChunkPos pos) {
        DcgServer dcg = DcgServer.get();
        if (dcg != null && dcg.streamer() != null && dcg.streamer().onVanillaUntrack(player, pos)) {
            return;
        }
        player.untrackChunk(pos);
    }

    /**
     * Stack of whether {@code updateChunkScheduling} was entered without a holder. Recorded at HEAD
     * because the method reassigns its holder parameter; a stack keeps re-entrant calls safe.
     */
    @org.spongepowered.asm.mixin.Unique
    private final java.util.ArrayDeque<Boolean> dcg$enteredWithoutHolder = new java.util.ArrayDeque<>();

    @Inject(method = "updateChunkScheduling", at = @At("HEAD"))
    private void dcg$beforeScheduling(long pos, int newLevel, @Nullable ChunkHolder holder, int oldLevel,
                                      CallbackInfoReturnable<ChunkHolder> cir) {
        dcg$enteredWithoutHolder.push(holder == null);
    }

    @Inject(method = "updateChunkScheduling", at = @At("RETURN"))
    private void dcg$onHolder(long pos, int newLevel, @Nullable ChunkHolder holder, int oldLevel,
                              CallbackInfoReturnable<ChunkHolder> cir) {
        boolean hadNoHolder = !dcg$enteredWithoutHolder.isEmpty() && dcg$enteredWithoutHolder.pop();
        if (hadNoHolder && cir.getReturnValue() != null) {
            DcgServer dcg = DcgServer.get();
            if (dcg != null) {
                dcg.onHolderCreated(level, pos);
            }
        }
    }
}
