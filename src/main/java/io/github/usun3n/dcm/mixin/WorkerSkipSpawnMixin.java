package io.github.usun3n.dcm.mixin;

import io.github.usun3n.dcm.DcmMode;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.progress.ChunkProgressListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Worker mode: do not load and keep the spawn area (441 chunks); the worker only ever loads
 * chunks for its tasks (spec §3.3). Saves start-up time and memory.
 */
@Mixin(MinecraftServer.class)
public abstract class WorkerSkipSpawnMixin {
    @Inject(method = "prepareLevels", at = @At("HEAD"), cancellable = true)
    private void dcm$skipSpawnInWorker(ChunkProgressListener listener, CallbackInfo ci) {
        if (DcmMode.current() == DcmMode.WORKER) {
            ci.cancel();
        }
    }
}
