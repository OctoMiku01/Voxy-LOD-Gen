package io.github.octomiku01.lodgen;

import java.util.Arrays;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import org.jetbrains.annotations.Nullable;

/**
 * Which chunks Voxy holds real blocks of, so the horizon never replaces them. Voxy's octree cannot tell: its finest
 * sections hold 2 x 2 chunks, next to a real one there can be placeholders of the horizon.
 * <p>
 * Everything real goes through {@link WorldUpdater#insertUpdate}. What was there before this start of the game is
 * found once per 32 x 32 chunks: placeholders are enlarged from coarser levels, so their 2 x 2 x 2 blocks are always
 * the same, which real terrain never is throughout.
 */
public final class RealChunks {
    private static final int LOCKS = 64;
    private static final int SECTION_LOCKS = 256;
    private static final Map<WorldEngine, RealChunks> BY_ENGINE = new WeakHashMap<>();

    /** One area is what a single L4 section covers */
    private static final class Area {
        final AtomicIntegerArray rows = new AtomicIntegerArray(32);
        boolean searched;

        boolean has(int cx, int cz) {
            return (this.rows.get(cz & 31) & 1 << (cx & 31)) != 0;
        }

        void add(int cx, int cz) {
            if (!this.has(cx, cz)) {
                this.rows.accumulateAndGet(cz & 31, 1 << (cx & 31), (a, b) -> a | b);
            }
        }
    }

    private record Clearing(int fromSectionY, int maxSectionY, int skyLight) {
    }

    private final Map<Long, Area> areas = new ConcurrentHashMap<>();
    private final Map<Long, Clearing> clearings = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock[] locks = new ReentrantReadWriteLock[LOCKS];
    private final Object[] sectionLocks = new Object[SECTION_LOCKS];

    private RealChunks() {
        for (int i = 0; i < LOCKS; i++) {
            this.locks[i] = new ReentrantReadWriteLock();
        }
        for (int i = 0; i < SECTION_LOCKS; i++) {
            this.sectionLocks[i] = new Object();
        }
    }

    public static RealChunks of(WorldEngine engine) {
        synchronized (BY_ENGINE) {
            return BY_ENGINE.computeIfAbsent(engine, e -> new RealChunks());
        }
    }

    private ReentrantReadWriteLock lockOf(int x4, int z4) {
        return this.locks[(x4 * 31 + z4) & (LOCKS - 1)];
    }

    /** Held while real blocks are written: many chunks at once, but never together with the horizon */
    public Lock insertLock(int cx, int cz) {
        return this.lockOf(cx >> 5, cz >> 5).readLock();
    }

    /**
     * Held while the first chunk of an L0 section is written, which copies the horizon from the coarse levels down to
     * the finer ones. Another chunk clearing what the horizon guessed above it goes the other way: at the same time,
     * the copy would bring back what was just cleared, and it stays in the air for good.
     */
    public Lock seedLock(int cx, int cz) {
        return this.horizonLock(cx >> 5, cz >> 5);
    }

    /** Held while one chunk section is written to all levels; never more than one of these at once */
    public Object sectionLock(int cx, int cy, int cz) {
        return this.sectionLocks[(cx * 31 + cz) * 31 + cy & (SECTION_LOCKS - 1)];
    }

    /** Held while the horizon writes into this area */
    Lock horizonLock(int x4, int z4) {
        return this.lockOf(x4, z4).writeLock();
    }

    private Area area(int x4, int z4) {
        return this.areas.computeIfAbsent(LodGenerator.pack(x4, z4), k -> new Area());
    }

    public void add(int cx, int cz) {
        this.area(cx >> 5, cz >> 5).add(cx, cz);
    }

    /**
     * What the horizon guessed above a real chunk goes away once the chunk's first section is written.
     *
     * @param fromSectionY first section above the chunk's own ones
     */
    void clearAbove(int cx, int cz, int fromSectionY, int maxSectionY, int skyLight) {
        if (fromSectionY <= maxSectionY) {
            this.clearings.put(LodGenerator.pack(cx, cz), new Clearing(fromSectionY, maxSectionY, skyLight));
        }
    }

    /** Removes a queued clear-above request if Voxy rejected the chunk's final section */
    void cancelClearAbove(int cx, int cz) {
        this.clearings.remove(LodGenerator.pack(cx, cz));
    }

    /** Before a section of a real chunk is written, with {@link #insertLock} held */
    public void beforeInsert(WorldEngine engine, int cx, int cz) {
        this.add(cx, cz);
        if (this.clearings.isEmpty()) {
            return;
        }
        Clearing clearing = this.clearings.remove(LodGenerator.pack(cx, cz));
        if (clearing == null) {
            return;
        }
        boolean[] solid = new boolean[clearing.maxSectionY - clearing.fromSectionY + 1];
        for (int y4 = clearing.fromSectionY >> 5; y4 <= clearing.maxSectionY >> 5; y4++) {
            findSolid(engine, WorldEngine.MAX_LOD_LAYER, y4, cx, cz, clearing.fromSectionY, solid);
        }
        VoxelizedSection air = null;
        for (int i = 0; i < solid.length; i++) {
            if (solid[i]) {
                if (air == null) {
                    air = VoxelizedSection.createEmpty();
                    Arrays.fill(air.section, Mapper.airWithLight(clearing.skyLight));
                }
                WorldUpdater.insertUpdate(engine, air.setPosition(cx, clearing.fromSectionY + i, cz));
            }
        }
    }

    /** Looks through every level, as finer ones can reach higher than the coarsest; only goes where Voxy has something */
    private static void findSolid(WorldEngine engine, int lvl, int sy, int cx, int cz, int fromSectionY, boolean[] solid) {
        int perSection = 2 << lvl;
        int first = Math.max(sy * perSection, fromSectionY);
        int last = Math.min(sy * perSection + perSection - 1, fromSectionY + solid.length - 1);
        if (first > last) {
            return;
        }
        WorldSection section = engine.acquireIfExists(lvl, cx >> (lvl + 1), sy, cz >> (lvl + 1));
        if (section == null) {
            return;
        }
        byte children;
        try {
            children = section.getNonEmptyChildren();
            long[] data = section._unsafeGetRawDataArray();
            for (int y = first; y <= last; y++) {
                if (!solid[y - fromSectionY]) {
                    solid[y - fromSectionY] = hasSolid(data, lvl, cx, y, cz);
                }
            }
        } finally {
            section.release();
        }
        if (lvl == 0) {
            return;
        }
        int column = (cx >> lvl & 1) | (cz >> lvl & 1) << 1;
        for (int oy = 0; oy < 2; oy++) {
            if ((children & 1 << (column | oy << 2)) != 0) {
                findSolid(engine, lvl - 1, sy << 1 | oy, cx, cz, fromSectionY, solid);
            }
        }
    }

    /** Whether the cells of one chunk section hold anything but air in a section of the given level */
    public static boolean hasSolid(long[] data, int lvl, int cx, int cy, int cz) {
        int size = 16 >> lvl;
        int mask = (2 << lvl) - 1;
        int fromX = (cx & mask) * size;
        int fromY = (cy & mask) * size;
        int fromZ = (cz & mask) * size;
        for (int y = fromY; y < fromY + size; y++) {
            for (int z = fromZ; z < fromZ + size; z++) {
                for (int x = fromX; x < fromX + size; x++) {
                    if (!Mapper.isAir(data[y << 10 | z << 5 | x])) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Finds the real chunks from earlier starts of the game, once per area. Not with a lock held, it can take a while */
    void search(WorldEngine engine, int x4, int z4, int minSectionY, int maxSectionY) {
        Area area = this.area(x4, z4);
        synchronized (area) {
            if (area.searched) {
                return;
            }
            // From the top: the surface shows it at once
            for (int y4 = maxSectionY >> 5; y4 >= minSectionY >> 5; y4--) {
                search(engine, area, WorldEngine.MAX_LOD_LAYER, x4, y4, z4);
            }
            area.searched = true;
        }
    }

    private static void search(WorldEngine engine, Area area, int lvl, int sx, int sy, int sz) {
        if (lvl == 0 && area.has(sx << 1, sz << 1) && area.has(sx << 1 | 1, sz << 1)
                && area.has(sx << 1, sz << 1 | 1) && area.has(sx << 1 | 1, sz << 1 | 1)) {
            return;
        }
        WorldSection section = engine.acquireIfExists(lvl, sx, sy, sz);
        if (section == null) {
            return;
        }
        byte children;
        try {
            children = section.getNonEmptyChildren();
            if (lvl == 0) {
                long[] data = section._unsafeGetRawDataArray();
                for (int i = 0; i < 4; i++) {
                    int cx = sx << 1 | i & 1;
                    int cz = sz << 1 | i >> 1;
                    if (!area.has(cx, cz) && hasDetail(data, (i & 1) << 4, (i >> 1) << 4)) {
                        area.add(cx, cz);
                    }
                }
                return;
            }
        } finally {
            section.release();
        }
        for (int child = 7; child >= 0; child--) {
            if ((children & 1 << child) != 0) {
                search(engine, area, lvl - 1, sx << 1 | child & 1, sy << 1 | child >> 2 & 1, sz << 1 | child >> 1 & 1);
            }
        }
    }

    private static boolean hasDetail(long[] data, int fromX, int fromZ) {
        for (int y = 30; y >= 0; y -= 2) {
            for (int z = fromZ; z < fromZ + 16; z += 2) {
                for (int x = fromX; x < fromX + 16; x += 2) {
                    int i = y << 10 | z << 5 | x;
                    long v = data[i];
                    if (data[i + 1] != v || data[i + 32] != v || data[i + 33] != v
                            || data[i + 1024] != v || data[i + 1025] != v || data[i + 1056] != v || data[i + 1057] != v) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** @return the columns of a section that belong to real chunks, or null if there are none */
    boolean @Nullable [] columnsOf(int lvl, int sx, int sz) {
        Area area = this.area(sx >> (4 - lvl), sz >> (4 - lvl));
        boolean[] columns = null;
        for (int vz = 0; vz < 32; vz++) {
            int cz = (sz << 5 | vz) << lvl >> 4;
            int row = area.rows.get(cz & 31);
            if (row == 0) {
                continue;
            }
            for (int vx = 0; vx < 32; vx++) {
                if ((row & 1 << (((sx << 5 | vx) << lvl >> 4) & 31)) != 0) {
                    if (columns == null) {
                        columns = new boolean[1024];
                    }
                    columns[vz << 5 | vx] = true;
                }
            }
        }
        return columns;
    }

    static boolean all(boolean @Nullable [] columns) {
        if (columns == null) {
            return false;
        }
        for (boolean column : columns) {
            if (!column) {
                return false;
            }
        }
        return true;
    }
}
