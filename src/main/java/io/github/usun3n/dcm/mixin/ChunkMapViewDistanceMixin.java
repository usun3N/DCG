package io.github.usun3n.dcm.mixin;

import io.github.usun3n.dcm.cache.ViewDistancePolicy;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Limits what the server ChunkMap tracks and loads to "simulation distance + 1" (spec §4.3).
 * Covers both the constructor call and later /server.properties changes, which all go through
 * {@code setViewDistance}.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapViewDistanceMixin {
    @ModifyVariable(method = "setViewDistance", at = @At("HEAD"), argsOnly = true)
    private int dcm$limitViewDistance(int requested) {
        return ViewDistancePolicy.effectiveViewDistance(requested);
    }
}
