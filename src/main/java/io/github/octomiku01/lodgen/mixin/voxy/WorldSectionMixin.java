package io.github.octomiku01.lodgen.mixin.voxy;

import io.github.octomiku01.lodgen.CoarseWorldSection;
import java.lang.invoke.VarHandle;
import me.cortex.voxy.common.world.WorldSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Lets {@code VoxyCoarseSink} register a coarse LOD section (L1..L3) in its parent's {@code nonEmptyChildren} bitmask
 * atomically. Voxy's own {@code updateEmptyChildState} only sets the bit when the child itself has non-empty children,
 * which is false for a coarse leaf section that has no L0 underneath yet.
 */
@Mixin(value = WorldSection.class, remap = false)
public abstract class WorldSectionMixin implements CoarseWorldSection {
    @Shadow
    @Final
    private static VarHandle NON_EMPTY_CHILD_HANDLE;

    @Shadow
    public abstract byte getNonEmptyChildren();

    @Override
    public int lodgen$markChildNonEmpty(int childIdx) {
        byte mask = (byte) (1 << childIdx);
        byte prev;
        byte next;
        do {
            prev = this.getNonEmptyChildren();
            next = (byte) (prev | mask);
            if (prev == next) {
                return 0;
            }
        } while (!NON_EMPTY_CHILD_HANDLE.compareAndSet((WorldSection) (Object) this, prev, next));
        return prev == 0 ? 2 : 1;
    }

    @Override
    public int lodgen$clearChildNonEmpty(int childIdx) {
        byte mask = (byte) ~(1 << childIdx);
        byte prev;
        byte next;
        do {
            prev = this.getNonEmptyChildren();
            next = (byte) (prev & mask);
            if (prev == next) {
                return 0;
            }
        } while (!NON_EMPTY_CHILD_HANDLE.compareAndSet((WorldSection) (Object) this, prev, next));
        return next == 0 ? 2 : 1;
    }
}
