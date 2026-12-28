package io.github.octomiku01.lodgen.mixin.voxy;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Allows coarse LOD leaf sections (L1..L3) written without L0 children to hold an empty pending child request just
 * like Voxy already does for top-level L4 leaves: the leaf keeps rendering its coarse mesh without per-frame request
 * loops or warning spam, and upgrades automatically as soon as finer or real LOD children arrive.
 */
@Mixin(value = NodeManager.class, remap = false)
public abstract class NodeManagerMixin {
    @Redirect(method = "makeLeafChildRequest",
            at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;contains(J)Z"),
            require = 0)
    private boolean lodgen$allowCoarseLeafRequest(LongOpenHashSet topLevelNodes, long pos) {
        return true;
    }

    @Redirect(method = "verifyNode",
            at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;contains(J)Z", ordinal = 1),
            require = 0)
    private boolean lodgen$allowCoarseLeafVerify(LongOpenHashSet topLevelNodes, long pos) {
        return true;
    }
}
