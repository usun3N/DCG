package io.github.usun3n.dcm.mixin;

import io.github.usun3n.dcm.finalize.FinalizeGate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Finalization budget (spec §6B): chunk main-thread tasks run between ticks through
 * {@code pollTaskInternal}. Vanilla lets them push the next tick back by up to 50 ms; the gate
 * caps that overrun with the adaptive budget. Blocking waits (managedBlock for a specific chunk)
 * do not pass through here and are never throttled.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
    @Shadow
    protected long nextTickTime;

    @Redirect(method = "pollTaskInternal",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;pollTask()Z"))
    private boolean dcm$gatedChunkTask(ServerChunkCache cache) {
        return FinalizeGate.poll(cache, this.nextTickTime);
    }
}
