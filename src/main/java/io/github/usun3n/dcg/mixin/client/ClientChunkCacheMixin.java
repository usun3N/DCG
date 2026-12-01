package io.github.usun3n.dcg.mixin.client;

import io.github.usun3n.dcg.client.ClientStreamState;
import net.minecraft.client.multiplayer.ClientChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Widens the client chunk storage so chunks streamed from blobs beyond the server's
 * radius are kept (spec §4.3; same technique as Bobby).
 */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin {
    @Inject(method = "calculateStorageRange", at = @At("RETURN"), cancellable = true, require = 0)
    private static void dcg$widenStorage(int serverRadius, CallbackInfoReturnable<Integer> cir) {
        int required = ClientStreamState.requiredStorageRadius();
        if (required > cir.getReturnValueI()) {
            cir.setReturnValue(required);
        }
    }
}
