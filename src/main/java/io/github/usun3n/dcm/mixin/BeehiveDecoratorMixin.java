package io.github.usun3n.dcm.mixin;

import java.util.Collections;
import java.util.List;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.treedecorators.BeehiveDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.TreeDecorator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla 1.20.1 picks the bee nest spot with {@code Collections.shuffle(list)}, i.e. an unseeded global
 * random: the same seed generates nests in different places each time. Shuffle with the decorator's
 * seeded random instead, so the result depends only on the world seed and chunk — required for
 * comparing results of two workers (spec §6A.5). Same distribution as vanilla.
 */
@Mixin(BeehiveDecorator.class)
public abstract class BeehiveDecoratorMixin {
    @Redirect(method = "place", at = @At(value = "INVOKE", target = "Ljava/util/Collections;shuffle(Ljava/util/List;)V"))
    private void dcm$seededShuffle(List<?> list, TreeDecorator.Context context) {
        shuffle(list, context.random());
    }

    private static <T> void shuffle(List<T> list, RandomSource random) {
        for (int i = list.size() - 1; i > 0; i--) {
            Collections.swap(list, i, random.nextInt(i + 1));
        }
    }
}
