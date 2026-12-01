package io.github.usun3n.dcg.mixin.client;

import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The radius the server announced; needed to rebuild the client chunk storage after the handshake. */
@Mixin(ClientPacketListener.class)
public interface ClientPacketListenerAccessor {
    @Accessor("serverChunkRadius")
    int dcg$getServerChunkRadius();
}
