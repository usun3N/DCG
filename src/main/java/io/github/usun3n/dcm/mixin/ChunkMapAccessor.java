package io.github.usun3n.dcm.mixin;

import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Access to ChunkMap internals. Feature A (spec §4.3) overrides the server view distance
 * to "simulation distance + 1"; this accessor is also the refmap smoke test.
 */
@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
    @Accessor("viewDistance")
    int dcm$getViewDistance();
}
