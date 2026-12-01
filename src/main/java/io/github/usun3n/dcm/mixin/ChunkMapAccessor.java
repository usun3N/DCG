package io.github.usun3n.dcm.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Access to ChunkMap internals for streaming (spec §4.3), injection (§3.5) and the worker (§3.3).
 */
@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
    @Accessor("viewDistance")
    int dcm$getViewDistance();

    @Accessor("pendingUnloads")
    Long2ObjectLinkedOpenHashMap<ChunkHolder> dcm$pendingUnloads();

    @Invoker("getVisibleChunkIfPresent")
    ChunkHolder dcm$getVisibleChunkIfPresent(long pos);

    @Invoker("getUpdatingChunkIfPresent")
    ChunkHolder dcm$getUpdatingChunkIfPresent(long pos);

    @Invoker("markPosition")
    byte dcm$markPosition(ChunkPos pos, ChunkStatus.ChunkType type);

    @Invoker("markPositionReplaceable")
    void dcm$markPositionReplaceable(ChunkPos pos);
}
