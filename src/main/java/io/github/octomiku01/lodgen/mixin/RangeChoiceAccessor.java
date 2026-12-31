package io.github.octomiku01.lodgen.mixin;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The parts of a {@code range_choice}, to find where the caves are carved into the terrain */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$RangeChoice")
public interface RangeChoiceAccessor {
    @Accessor("input")
    DensityFunction lodgen$input();

    @Accessor("maxExclusive")
    double lodgen$maxExclusive();

    @Accessor("whenInRange")
    DensityFunction lodgen$whenInRange();
}
