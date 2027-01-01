package io.github.octomiku01.lodgen.mixin.voxy;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.octomiku01.lodgen.CoarseWorldSection;
import io.github.octomiku01.lodgen.RealChunks;
import io.github.octomiku01.lodgen.VoxyCoarseSink;
import java.util.concurrent.locks.Lock;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates temporary gaps and exposed underground black slabs when real L0 chunks/LODs arrive inside an area
 * currently rendered from coarse Horizon sections (L1..L4).
 * <p>
 * Voxy's octree hides an entire parent section (all 8 octants) the moment {@code parent.nonEmptyChildren != 0} and
 * renders only the children whose bits are set. Without sibling seeding, ingesting a lower sub-chunk (e.g. Y=0..63)
 * hides the parent's upper terrain (Y=64..127) and neighboring octants, exposing a black underground slab until every
 * chunk in the parent is generated.
 * <p>
 * Note that Voxy initializes empty sections with {@code Mapper.airWithLight(15)} ({@code != 0L}), so upsampling must
 * unconditionally overwrite cells once a section is confirmed empty ({@code !hasAnySolid}).
 */
@Mixin(value = WorldUpdater.class, remap = false)
public abstract class WorldUpdaterMixin {
    @WrapMethod(method = "insertUpdate")
    private static void lodgen$insertRealSection(WorldEngine into, VoxelizedSection section, Operation<Void> original) {
        if (!into.isLive() || VoxyCommon.IS_MINE_IN_ABYSS) {
            original.call(into, section);
            return;
        }
        RealChunks real = RealChunks.of(into);
        if (!lodgen$needsSeeding(into, section)) {
            Lock lock = real.insertLock(section.x, section.z);
            lock.lock();
            try {
                // Another chunk can have cleared it since, and a shared lock cannot become the exclusive one
                if (!lodgen$needsSeeding(into, section)) {
                    lodgen$insertLocked(into, real, section, original, false);
                    return;
                }
            } finally {
                lock.unlock();
            }
        }
        Lock lock = real.seedLock(section.x, section.z);
        lock.lock();
        try {
            lodgen$insertLocked(into, real, section, original, true);
        } finally {
            lock.unlock();
        }
    }

    @Unique
    private static void lodgen$insertLocked(WorldEngine into, RealChunks real, VoxelizedSection section, Operation<Void> original,
            boolean seeding) {
        real.beforeInsert(into, section.x, section.z);
        // The server's LOD and the chunk Voxy takes from the game can come at the same time. Written together, one could
        // win in the finer levels and the other one in the coarser ones
        synchronized (real.sectionLock(section.x, section.y, section.z)) {
            boolean newL0 = seeding && lodgen$seedTargetChain(into, section);
            original.call(into, section);
            if (section.lvl0NonAirCount == 0) {
                // When an empty section hits an already-air L0, WorldUpdater breaks out at lvl 0 without touching
                // L1..L4. Clear any stale Horizon voxels there so overestimated peaks never remain floating.
                lodgen$clearAirInParents(into, section);
            } else if (newL0) {
                lodgen$seedMissingSiblings(into, section);
            }
        }
    }

    /** Whether this is the first chunk in its L0 section, whose other parts get placeholders from the horizon */
    @Unique
    private static boolean lodgen$needsSeeding(WorldEngine into, VoxelizedSection section) {
        if (section.lvl0NonAirCount == 0) {
            return false;
        }
        WorldSection l0 = into.acquire(0, section.x >> 1, section.y >> 1, section.z >> 1);
        try {
            return l0.getNonEmptyChildren() == 0;
        } finally {
            l0.release();
        }
    }

    /** @return whether there was nothing in the L0 section yet */
    @Unique
    private static boolean lodgen$seedTargetChain(WorldEngine into, VoxelizedSection section) {
        int sx0 = section.x >> 1;
        int sy0 = section.y >> 1;
        int sz0 = section.z >> 1;
        WorldSection l0 = into.acquire(0, sx0, sy0, sz0);
        try {
            // Fast path: L0 is already populated (or already seeded when its first chunk arrived)
            if (l0.getNonEmptyChildren() != 0) {
                return false;
            }
            WorldSection[] secs = new WorldSection[WorldEngine.MAX_LOD_LAYER + 1];
            secs[0] = l0;
            try {
                for (int lvl = 1; lvl <= WorldEngine.MAX_LOD_LAYER; lvl++) {
                    secs[lvl] = into.acquire(lvl, section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));
                }
                for (int childLvl = WorldEngine.MAX_LOD_LAYER - 1; childLvl >= 0; childLvl--) {
                    WorldSection child = secs[childLvl];
                    if (child.getNonEmptyChildren() != 0) {
                        continue;
                    }
                    WorldSection parent = secs[childLvl + 1];
                    int cx = section.x >> (childLvl + 1);
                    int cy = section.y >> (childLvl + 1);
                    int cz = section.z >> (childLvl + 1);
                    synchronized (VoxyCoarseSink.sectionLock(childLvl, cx, cy, cz)) {
                        if (child.getNonEmptyChildren() != 0) {
                            continue;
                        }
                        long[] dst = child._unsafeGetRawDataArray();
                        if (lodgen$hasAnySolid(dst)) {
                            continue;
                        }
                        long[] src = parent._unsafeGetRawDataArray();
                        int ox = (cx & 1) << 4;
                        int oy = (cy & 1) << 4;
                        int oz = (cz & 1) << 4;
                        if (!lodgen$hasSolidInOctant(src, ox, oy, oz)) {
                            continue;
                        }
                        if (childLvl == 0) {
                            // Leave the incoming sub-chunk's own 16x16x16 octant untouched (default air) so
                            // WorldUpdater sees nonAirCount == 0 -> nonAirCountDelta == lvl0NonAirCount > 0 ->
                            // updateLvl0State() flips 0 -> 0xFF and bubbles emptinessStateChange == 2 cleanly up.
                            int skipX = (section.x & 1) << 3;
                            int skipY = (section.y & 1) << 3;
                            int skipZ = (section.z & 1) << 3;
                            int addedNonAir = lodgen$upsampleOctantSkipSub(src, ox, oy, oz, dst, skipX, skipY, skipZ);
                            if (addedNonAir > 0) {
                                child.addNonEmptyBlockCount(addedNonAir);
                            }
                        } else {
                            lodgen$upsampleOctant(src, ox, oy, oz, dst);
                            VoxyCoarseSink.markSeeded(into, child.key);
                            into.markDirty(child, WorldEngine.UPDATE_TYPE_BLOCK_BIT, 0x3F);
                        }
                    }
                }
            } finally {
                for (int lvl = 1; lvl <= WorldEngine.MAX_LOD_LAYER; lvl++) {
                    if (secs[lvl] != null) {
                        secs[lvl].release();
                    }
                }
            }
            return true;
        } finally {
            l0.release();
        }
    }

    /**
     * After {@code WorldUpdater} has cleanly bubbled {@code nonEmptyChildren} up the ancestry chain, seed any missing
     * solid sibling octants (including upper Y octants above Y=64!) so Voxy hiding the parent section never exposes
     * missing neighboring or upper-half terrain.
     */
    @Unique
    private static void lodgen$seedMissingSiblings(WorldEngine into, VoxelizedSection section) {
        for (int parentLvl = WorldEngine.MAX_LOD_LAYER; parentLvl >= 1; parentLvl--) {
            int px = section.x >> (parentLvl + 1);
            int py = section.y >> (parentLvl + 1);
            int pz = section.z >> (parentLvl + 1);
            WorldSection parent = into.acquire(parentLvl, px, py, pz);
            try {
                byte existing = parent.getNonEmptyChildren();
                if (existing == 0 || (existing & 0xFF) == 0xFF) {
                    continue;
                }
                long[] src = parent._unsafeGetRawDataArray();
                int childLvl = parentLvl - 1;
                boolean anyLinked = false;
                for (int childIdx = 0; childIdx < 8; childIdx++) {
                    if ((existing & (1 << childIdx)) != 0) {
                        continue;
                    }
                    int ox = childIdx & 1;
                    int oz = (childIdx >> 1) & 1;
                    int oy = (childIdx >> 2) & 1;
                    if (!lodgen$hasSolidInOctant(src, ox << 4, oy << 4, oz << 4)) {
                        continue;
                    }
                    int cx = (px << 1) | ox;
                    int cy = (py << 1) | oy;
                    int cz = (pz << 1) | oz;
                    boolean ready = false;
                    WorldSection sibling = into.acquire(childLvl, cx, cy, cz);
                    try {
                        synchronized (VoxyCoarseSink.sectionLock(childLvl, cx, cy, cz)) {
                            long[] dst = sibling._unsafeGetRawDataArray();
                            if (!lodgen$hasAnySolid(dst)) {
                                if (childLvl == 0) {
                                    if (sibling.getNonEmptyChildren() == 0) {
                                        int addedNonAir = lodgen$upsampleOctantCount(src, ox << 4, oy << 4, oz << 4, dst);
                                        if (addedNonAir > 0) {
                                            sibling.addNonEmptyBlockCount(addedNonAir);
                                            boolean changedState = sibling.updateLvl0State();
                                            into.markDirty(sibling, WorldEngine.UPDATE_TYPE_BLOCK_BIT
                                                    | (changedState ? WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0), 0x3F);
                                            ready = true;
                                        }
                                    } else {
                                        ready = true;
                                    }
                                } else {
                                    lodgen$upsampleOctant(src, ox << 4, oy << 4, oz << 4, dst);
                                    VoxyCoarseSink.markSeeded(into, sibling.key);
                                    into.markDirty(sibling, WorldEngine.UPDATE_TYPE_BLOCK_BIT, 0x3F);
                                    ready = true;
                                }
                            } else {
                                if (childLvl == 0 && sibling.getNonEmptyChildren() == 0 && sibling.getNonEmptyBlockCount() > 0) {
                                    sibling.updateLvl0State();
                                }
                                ready = childLvl > 0 || sibling.getNonEmptyChildren() != 0;
                            }
                        }
                    } finally {
                        sibling.release();
                    }
                    if (ready && ((CoarseWorldSection) (Object) parent).lodgen$markChildNonEmpty(childIdx) != 0) {
                        anyLinked = true;
                    }
                }
                if (anyLinked) {
                    into.markDirty(parent, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT, 0);
                }
            } finally {
                parent.release();
            }
        }
    }

    /** With the light of the section itself: caves and the Nether are dark */
    @Unique
    private static void lodgen$clearAirInParents(WorldEngine into, VoxelizedSection section) {
        for (int lvl = 1; lvl <= WorldEngine.MAX_LOD_LAYER; lvl++) {
            WorldSection sec = into.acquireIfExists(lvl, section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));
            if (sec == null) {
                continue;
            }
            try {
                if (RealChunks.hasSolid(sec._unsafeGetRawDataArray(), lvl, section.x, section.y, section.z)) {
                    WorldUpdater.insertSectionLvlIntoWorld(section, sec);
                    into.markDirty(sec, WorldEngine.UPDATE_TYPE_BLOCK_BIT, 0x3F);
                }
            } finally {
                sec.release();
            }
        }
    }

    @Unique
    private static boolean lodgen$hasAnySolid(long[] data) {
        for (int i = 0; i < data.length; i++) {
            if (!Mapper.isAir(data[i])) {
                return true;
            }
        }
        return false;
    }

    @Unique
    private static boolean lodgen$hasSolidInOctant(long[] src, int ox, int oy, int oz) {
        for (int py = 0; py < 16; py++) {
            int yOff = (oy + py) << 10;
            for (int pz = 0; pz < 16; pz++) {
                int yzOff = yOff | ((oz + pz) << 5) | ox;
                for (int px = 0; px < 16; px++) {
                    if (!Mapper.isAir(src[yzOff + px])) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Unique
    private static void lodgen$upsampleOctant(long[] src, int ox, int oy, int oz, long[] dst) {
        for (int py = 0; py < 16; py++) {
            int srcY = (oy + py) << 10;
            int dstY = (py << 1) << 10;
            for (int pz = 0; pz < 16; pz++) {
                int srcYZ = srcY | ((oz + pz) << 5) | ox;
                int dstYZ = dstY | ((pz << 1) << 5);
                for (int px = 0; px < 16; px++) {
                    long v = src[srcYZ + px];
                    int base = dstYZ | (px << 1);
                    dst[base] = v;
                    dst[base + 1] = v;
                    dst[base + 32] = v;
                    dst[base + 33] = v;
                    dst[base + 1024] = v;
                    dst[base + 1025] = v;
                    dst[base + 1056] = v;
                    dst[base + 1057] = v;
                }
            }
        }
    }

    @Unique
    private static int lodgen$upsampleOctantCount(long[] src, int ox, int oy, int oz, long[] dst) {
        int addedNonAir = 0;
        for (int py = 0; py < 16; py++) {
            int srcY = (oy + py) << 10;
            int dstY = (py << 1) << 10;
            for (int pz = 0; pz < 16; pz++) {
                int srcYZ = srcY | ((oz + pz) << 5) | ox;
                int dstYZ = dstY | ((pz << 1) << 5);
                for (int px = 0; px < 16; px++) {
                    long v = src[srcYZ + px];
                    int base = dstYZ | (px << 1);
                    dst[base] = v;
                    dst[base + 1] = v;
                    dst[base + 32] = v;
                    dst[base + 33] = v;
                    dst[base + 1024] = v;
                    dst[base + 1025] = v;
                    dst[base + 1056] = v;
                    dst[base + 1057] = v;
                    if (!Mapper.isAir(v)) {
                        addedNonAir += 8;
                    }
                }
            }
        }
        return addedNonAir;
    }

    @Unique
    private static int lodgen$upsampleOctantSkipSub(
            long[] src, int ox, int oy, int oz, long[] dst, int skipX, int skipY, int skipZ) {
        int addedNonAir = 0;
        for (int py = 0; py < 16; py++) {
            boolean inSkipY = py >= skipY && py < skipY + 8;
            int srcY = (oy + py) << 10;
            int dstY = (py << 1) << 10;
            for (int pz = 0; pz < 16; pz++) {
                boolean inSkipYZ = inSkipY && pz >= skipZ && pz < skipZ + 8;
                int srcYZ = srcY | ((oz + pz) << 5) | ox;
                int dstYZ = dstY | ((pz << 1) << 5);
                for (int px = 0; px < 16; px++) {
                    if (inSkipYZ && px >= skipX && px < skipX + 8) {
                        continue;
                    }
                    long v = src[srcYZ + px];
                    int base = dstYZ | (px << 1);
                    dst[base] = v;
                    dst[base + 1] = v;
                    dst[base + 32] = v;
                    dst[base + 33] = v;
                    dst[base + 1024] = v;
                    dst[base + 1025] = v;
                    dst[base + 1056] = v;
                    dst[base + 1057] = v;
                    if (!Mapper.isAir(v)) {
                        addedNonAir += 8;
                    }
                }
            }
        }
        return addedNonAir;
    }
}
