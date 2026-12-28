package io.github.octomiku01.lodgen.mixin.voxy;

import java.util.List;
import me.cortex.voxy.client.core.model.ModelFactory;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Guards against a race in Voxy's {@code ModelFactory.processTextureBakeResult} where {@code this.biomes} can
 * temporarily contain a {@code null} gap while multiple threads register biomes concurrently, causing a
 * {@code NullPointerException} inside {@code Biome.getFoliageColor()} on the render thread.
 */
@Mixin(value = ModelFactory.class, remap = false)
public abstract class ModelFactoryMixin {
    @Inject(method = "captureColourConstant", at = @At("HEAD"), cancellable = true, require = 0)
    private static void lodgen$guardNullBiome(
            List<BlockTintSource> tintSources, BlockState state, Biome biome, CallbackInfoReturnable<Integer> cir) {
        if (biome == null) {
            cir.setReturnValue(-1);
        }
    }
}
