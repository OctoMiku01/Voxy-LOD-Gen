package io.github.octomiku01.lodgen;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Writes coarse horizon LODs directly into Voxy's {@link WorldEngine} at LOD levels 1..4 (2..16 blocks per voxel),
 * bypassing L0 chunk voxelization and mipping completely. One L4 section covers 32 x 32 chunks (1,024 chunks) in a
 * single 32 x 32 x 32 voxel cube.
 * <p>
 * Driven by server-analysed {@link HorizonStyles.DimensionStyles} (supporting modded biomes, custom dimensions,
 * elevation bands, procedural trees/fungi with slope checks, floating-island undersides, and Nether caverns), with a
 * built-in Vanilla fallback if styles have not arrived yet. Never overwrites real chunks ({@link RealChunks}).
 */
public final class VoxyCoarseSink implements CoarseSink {
    private static final int MAX_ACTIVE_SECTIONS = 4096;
    private static final int FILLER_DEPTH = 3;
    private static final int DEFAULT_END_UNDERSIDE = 20;
    private static final int BEDROCK_THICKNESS = 4;
    private static final int UNCHANGED = Integer.MIN_VALUE;
    private static final Object[] SECTION_LOCKS = createSectionLocks();
    /**
     * Sections (L1..L3) per {@link WorldEngine} that were only enlarged from a coarser level so far. Lets finer Horizon
     * passes (L3 -&gt; L2 -&gt; L1) upgrade them in-place until their own pass writes them. Says nothing about real
     * chunks, see {@link RealChunks}.
     */
    private static final Map<WorldEngine, Set<Long>> SEEDED_BY_ENGINE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static Set<Long> seededOf(WorldEngine engine) {
        synchronized (SEEDED_BY_ENGINE) {
            return SEEDED_BY_ENGINE.computeIfAbsent(engine, e -> ConcurrentHashMap.newKeySet());
        }
    }

    public static void markSeeded(WorldEngine engine, long sectionKey) {
        seededOf(engine).add(sectionKey);
    }

    public static boolean isSeeded(WorldEngine engine, long sectionKey) {
        Set<Long> set;
        synchronized (SEEDED_BY_ENGINE) {
            set = SEEDED_BY_ENGINE.get(engine);
        }
        return set != null && set.contains(sectionKey);
    }

    public static void unmarkSeeded(WorldEngine engine, long sectionKey) {
        Set<Long> set;
        synchronized (SEEDED_BY_ENGINE) {
            set = SEEDED_BY_ENGINE.get(engine);
        }
        if (set != null) {
            set.remove(sectionKey);
        }
    }

    private static Object[] createSectionLocks() {
        Object[] locks = new Object[256];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    /** Shared striped lock for section seeding between {@code WorldUpdaterMixin} and {@code VoxyCoarseSink}. */
    public static Object sectionLock(int lvl, int x, int y, int z) {
        int h = (lvl * 31 + x * 73856093) ^ (y * 19349663) ^ (z * 83492791);
        return SECTION_LOCKS[h & 255];
    }

    private final Level level;
    private final WorldIdentifier world;
    private final int minY;
    private final int maxY;
    /** Highest block under a ceiling: the Nether's roof is far below the top of its build height */
    private final int roofY;
    private volatile @Nullable HorizonStyles.DimensionStyles fixedStyles;
    private volatile @Nullable MapperCache mapperCache;

    private record MapperCache(
            Mapper mapper,
            ConcurrentHashMap<BlockState, Integer> blockIds,
            ConcurrentHashMap<Holder<Biome>, Integer> biomeIds) {
        MapperCache(Mapper mapper) {
            this(mapper, new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
        }
    }

    private record Ground(
            int topBlock,
            int highTopBlock,
            int highElevationY,
            int fillerBlock,
            int deepBlock,
            int underwaterBlock,
            int fluidBlock,
            int iceBlock,
            int trunkBlock,
            int leavesBlock,
            byte treeShape,
            int treeDensity,
            int treeHeight,
            boolean frozenWater,
            boolean badlands) {
    }

    private VoxyCoarseSink(Level level, WorldIdentifier world) {
        this.level = level;
        this.world = world;
        this.minY = level.getMinY();
        this.maxY = level.getMaxY();
        this.roofY = Math.min(this.maxY, this.minY + level.dimensionType().logicalHeight() - 1);
    }

    public static @Nullable VoxyCoarseSink create(Level level) {
        WorldIdentifier world = WorldIdentifier.of(level);
        if (world == null) {
            return null;
        }
        return new VoxyCoarseSink(level, world);
    }

    private @Nullable HorizonStyles.DimensionStyles activeStyles() {
        HorizonStyles.DimensionStyles cached = this.fixedStyles;
        if (cached != null) {
            return cached;
        }
        if (this.level instanceof ServerLevel serverLevel) {
            cached = HorizonStyles.of(serverLevel);
            this.fixedStyles = cached;
            return cached;
        }
        return HorizonStyles.clientOf(this.level.dimension());
    }

    @Override
    public boolean busy() {
        WorldEngine engine = this.world.getOrCreateEngine();
        return engine == null || !engine.isLive() || engine.getActiveSectionCount() > MAX_ACTIVE_SECTIONS;
    }

    @Override
    public boolean writeGroup(int lvl, java.util.List<CoarseSink.Column> columns) {
        if (columns.isEmpty()) {
            return true;
        }
        WorldEngine engine = this.world.getOrCreateEngine();
        if (engine == null || !engine.isLive()) {
            return false;
        }
        int toL4 = WorldEngine.MAX_LOD_LAYER - lvl;
        RealChunks real = RealChunks.of(engine);
        for (CoarseSink.Column col : columns) {
            this.search(engine, real, col.sx() >> toL4, col.sz() >> toL4);
        }
        // A group has one parent, so it is all in one area. Held until the sections are linked: a real chunk only finds
        // what the horizon guessed above it by the links
        Lock lock = real.horizonLock(columns.getFirst().sx() >> toL4, columns.getFirst().sz() >> toL4);
        lock.lock();
        try {
            return this.writeGroupLocked(lvl, columns);
        } finally {
            lock.unlock();
        }
    }

    private void search(WorldEngine engine, RealChunks real, int x4, int z4) {
        engine.acquireRef();
        try {
            real.search(engine, x4, z4, this.level.getMinSectionY(), this.level.getMaxSectionY());
        } finally {
            engine.releaseRef();
        }
    }

    private boolean writeGroupLocked(int lvl, java.util.List<CoarseSink.Column> columns) {
        IntArrayList[] written = new IntArrayList[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            CoarseSink.Column col = columns.get(i);
            IntArrayList ys = this.writeColumn(lvl, col.sx(), col.sz(), col.heights(), col.secondaryHeights(), col.biomes());
            if (ys == null) {
                return false;
            }
            written[i] = ys;
        }
        if (lvl < WorldEngine.MAX_LOD_LAYER) {
            for (int i = 0; i < columns.size(); i++) {
                CoarseSink.Column col = columns.get(i);
                this.linkChildren(lvl, col.sx(), col.sz(), written[i]);
            }
        }
        return true;
    }

    public @Nullable IntArrayList writeColumn(int lvl, int sx, int sz, int[] heights, @Nullable int[] secondaryHeights, Holder<Biome>[] biomes) {
        WorldEngine engine = this.world.getOrCreateEngine();
        if (engine == null || !engine.isLive()) {
            return null;
        }
        engine.acquireRef();
        try {
            if (!engine.isLive()) {
                return null;
            }
            Mapper mapper = engine.getMapper();
            MapperCache cache = this.mapperCache;
            if (cache == null || cache.mapper != mapper) {
                cache = new MapperCache(mapper);
                this.mapperCache = cache;
            }
            int x4 = sx >> (WorldEngine.MAX_LOD_LAYER - lvl);
            int z4 = sz >> (WorldEngine.MAX_LOD_LAYER - lvl);
            RealChunks real = RealChunks.of(engine);
            real.search(engine, x4, z4, this.level.getMinSectionY(), this.level.getMaxSectionY());
            Lock lock = real.horizonLock(x4, z4);
            lock.lock();
            try {
                return this.writeColumnLocked(engine, real, mapper, lvl, sx, sz, heights, secondaryHeights, biomes);
            } finally {
                lock.unlock();
            }
        } finally {
            engine.releaseRef();
        }
    }

    public void linkChildren(int childLvl, int cx, int cz, IntArrayList childSectionYs) {
        if (childLvl >= WorldEngine.MAX_LOD_LAYER || childSectionYs.isEmpty()) {
            return;
        }
        WorldEngine engine = this.world.getOrCreateEngine();
        if (engine == null || !engine.isLive()) {
            return;
        }
        engine.acquireRef();
        try {
            if (!engine.isLive()) {
                return;
            }
            for (int i = 0; i < childSectionYs.size(); i++) {
                this.bubbleChildBit(engine, childLvl, cx, childSectionYs.getInt(i), cz);
            }
        } finally {
            engine.releaseRef();
        }
    }

    private void bubbleChildBit(WorldEngine engine, int childLvl, int cx, int cy, int cz) {
        int lvl = childLvl;
        int x = cx;
        int y = cy;
        int z = cz;
        while (lvl < WorldEngine.MAX_LOD_LAYER) {
            int px = x >> 1;
            int py = y >> 1;
            int pz = z >> 1;
            int childIdx = WorldSection.getChildIndex(x, y, z);
            WorldSection parent = engine.acquire(lvl + 1, px, py, pz);
            int change;
            try {
                change = ((CoarseWorldSection) (Object) parent).lodgen$markChildNonEmpty(childIdx);
                if (change != 0) {
                    engine.markDirty(parent, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT, 0);
                }
            } finally {
                parent.release();
            }
            if (change != 2) {
                break;
            }
            lvl++;
            x = px;
            y = py;
            z = pz;
        }
    }

    private IntArrayList writeColumnLocked(
            WorldEngine engine,
            RealChunks real,
            Mapper mapper,
            int lvl,
            int sx,
            int sz,
            int[] heights,
            @Nullable int[] secondaryHeights,
            Holder<Biome>[] biomes) {
        boolean[] realCol = real.columnsOf(lvl, sx, sz);
        if (RealChunks.all(realCol)) {
            return new IntArrayList();
        }
        HorizonStyles.DimensionStyles styles = this.activeStyles();
        byte mode = styles != null ? styles.mode()
                : this.level.dimensionType().hasCeiling() ? HorizonStyles.MODE_CEILING
                : this.level.dimension().equals(Level.END) || this.level.getSeaLevel() <= this.minY ? HorizonStyles.MODE_FLOATING
                : HorizonStyles.MODE_NORMAL;
        int seaLevel = styles != null ? styles.seaLevel() : this.level.getSeaLevel();
        boolean hasFluid = mode == HorizonStyles.MODE_CEILING || (mode == HorizonStyles.MODE_NORMAL && seaLevel > this.minY);
        BlockState defaultFluid = styles != null ? styles.defaultFluid()
                : mode == HorizonStyles.MODE_CEILING ? Blocks.LAVA.defaultBlockState() : Blocks.WATER.defaultBlockState();
        BlockState defaultBlock = styles != null ? styles.defaultBlock()
                : mode == HorizonStyles.MODE_FLOATING ? Blocks.END_STONE.defaultBlockState()
                : mode == HorizonStyles.MODE_CEILING ? Blocks.NETHERRACK.defaultBlockState()
                : Blocks.STONE.defaultBlockState();

        int scale = 1 << lvl;
        int sectionShift = lvl + 5;
        int originX = sx << sectionShift;
        int originZ = sz << sectionShift;

        Ground[] ground = new Ground[1024];
        int[] biomeMapped = new int[1024];
        int lowest = Integer.MAX_VALUE;
        int highest = Integer.MIN_VALUE;
        boolean anySolid = false;

        int stoneId = this.blockId(mapper, Blocks.STONE.defaultBlockState());
        int deepslateId = this.blockId(mapper, Blocks.DEEPSLATE.defaultBlockState());
        int bedrockId = this.blockId(mapper, Blocks.BEDROCK.defaultBlockState());
        int fluidId = this.blockId(mapper, defaultFluid);
        int iceId = this.blockId(mapper, Blocks.ICE.defaultBlockState());
        int terracottaOrange = this.blockId(mapper, Blocks.DYED_TERRACOTTA.orange().defaultBlockState());
        int terracottaRed = this.blockId(mapper, Blocks.DYED_TERRACOTTA.red().defaultBlockState());
        int terracottaYellow = this.blockId(mapper, Blocks.DYED_TERRACOTTA.yellow().defaultBlockState());
        int terracottaPlain = this.blockId(mapper, Blocks.TERRACOTTA.defaultBlockState());
        boolean fluidIsLava = defaultFluid.is(Blocks.LAVA);

        for (int vz = 0; vz < 32; vz++) {
            int wz = originZ + (vz << lvl) + (scale >> 1);
            int row = vz << 5;
            for (int vx = 0; vx < 32; vx++) {
                int idx = row + vx;
                int h = heights[idx];
                Holder<Biome> biome = biomes[idx];
                biomeMapped[idx] = this.biomeId(mapper, biome);
                if (mode != HorizonStyles.MODE_CEILING && h <= this.minY) {
                    continue;
                }
                anySolid = true;
                Ground g = this.resolveGround(mapper, styles, mode, defaultBlock, fluidId, iceId, stoneId,
                        originX + (vx << lvl) + (scale >> 1), wz, h, seaLevel, biome);
                ground[idx] = g;
                if (mode == HorizonStyles.MODE_CEILING) {
                    lowest = this.minY;
                    highest = this.roofY;
                } else if (mode == HorizonStyles.MODE_FLOATING) {
                    int bottom = secondaryHeights != null ? secondaryHeights[idx] : Math.max(this.minY, h - DEFAULT_END_UNDERSIDE);
                    lowest = Math.min(lowest, Math.max(this.minY, bottom));
                    int top = h + (g.treeShape != HorizonStyles.TREE_NONE ? Math.max(12, g.treeHeight + scale * 2) : 0);
                    highest = Math.max(highest, top);
                } else {
                    int floor = Math.min(h - scale * 2, seaLevel - scale * 2);
                    lowest = Math.min(lowest, floor);
                    int top = Math.max(h, hasFluid ? seaLevel : h);
                    if (g.treeShape != HorizonStyles.TREE_NONE) {
                        top += Math.max(12, g.treeHeight + scale * 2);
                    }
                    highest = Math.max(highest, top);
                }
            }
        }

        IntArrayList writtenYs = new IntArrayList(4);
        if (!anySolid) {
            return writtenYs;
        }

        int minSy = Math.max(this.minY >> sectionShift, lowest >> sectionShift);
        int maxSy = Math.min(this.maxY >> sectionShift, highest >> sectionShift);
        long litAir = Mapper.airWithLight(15);
        long darkAir = Mapper.airWithLight(0);

        // Older versions filled everything above the roof with rock; only looked at where Voxy has something
        int topSy = mode == HorizonStyles.MODE_CEILING ? this.maxY >> sectionShift : maxSy;
        long airAboveRoof = Mapper.airWithLight(this.level.dimensionType().hasSkyLight() ? 15 : 0);

        int syCount = topSy - minSy + 1;
        WorldSection[] secs = new WorldSection[syCount];
        try {
            for (int i = 0; i < syCount; i++) {
                int sy = minSy + i;
                secs[i] = sy <= maxSy ? engine.acquire(lvl, sx, sy, sz) : engine.acquireIfExists(lvl, sx, sy, sz);
            }

            for (int i = 0; i < syCount; i++) {
                int sy = minSy + i;
                int baseY = sy << sectionShift;
                WorldSection section = secs[i];
                if (section == null) {
                    continue;
                }
                byte existingChildren = section.getNonEmptyChildren();
                unmarkSeeded(engine, section.key);
                long[] data = section._unsafeGetRawDataArray();
                boolean nonEmpty = false;
                boolean changed = false;

                for (int vz = 0; vz < 32; vz++) {
                    int wz = originZ + (vz << lvl);
                    int row = vz << 5;
                    for (int vx = 0; vx < 32; vx++) {
                        int idx2d = row + vx;
                        int h = heights[idx2d];
                        int secH = secondaryHeights != null ? secondaryHeights[idx2d] : this.minY;
                        Ground g = ground[idx2d];
                        int bId = biomeMapped[idx2d];

                        // Preserve every column that already holds real terrain at ANY Y in this (lvl, sx, sz) column.
                        if (realCol != null && realCol[idx2d]) {
                            if (!nonEmpty && columnHasSolid(data, vx, vz)) {
                                nonEmpty = true;
                            }
                            continue;
                        }

                        // Tree / fungus column parameters computed once per (vx, vz)
                        int treeTop = h;
                        int treeCanopyBottom = h;
                        boolean hasTrunk = false;
                        if (g != null && g.treeShape != HorizonStyles.TREE_NONE) {
                            boolean allowTree = switch (mode) {
                                case HorizonStyles.MODE_CEILING -> secH > h + Math.max(6, g.treeHeight + 2) && h >= seaLevel;
                                case HorizonStyles.MODE_FLOATING -> h > this.minY && !isSteep(heights, vx, vz, scale);
                                default -> (!hasFluid || h >= seaLevel) && !isSteep(heights, vx, vz, scale);
                            };
                            // In badlands, trees only grow on the plateau above the bare sand
                            if (g.badlands && g.highElevationY != HorizonStyles.NO_HIGH_BAND && h < g.highElevationY) {
                                allowTree = false;
                            }
                            if (allowTree) {
                                int wx = originX + (vx << lvl);
                                int treeInfo = treeColumn(wx, wz, scale, g.treeShape, g.treeDensity, g.treeHeight);
                                if (treeInfo != 0) {
                                    int canopyOffset = treeInfo & 0xFF;
                                    int canopyThickness = (treeInfo >>> 8) & 0xFF;
                                    hasTrunk = (treeInfo & 0x10000) != 0;
                                    treeCanopyBottom = h + canopyOffset;
                                    treeTop = treeCanopyBottom + canopyThickness;
                                    if (mode == HorizonStyles.MODE_CEILING) {
                                        treeTop = Math.min(treeTop, secH - 1);
                                    }
                                }
                            }
                        }

                        int minNeighborH = minNeighborHeight(heights, vx, vz, h);
                        for (int vy = 0; vy < 32; vy++) {
                            int cellIdx = (vy << 10) | (vz << 5) | vx;
                            int y = baseY + (vy << lvl);
                            long voxel;
                            if (g == null) {
                                voxel = litAir;
                            } else if (y + scale <= this.minY) {
                                // Sections of the coarse levels reach far below the world, down to y -512 for L4
                                voxel = darkAir;
                            } else if (mode == HorizonStyles.MODE_CEILING) {
                                voxel = y > this.roofY ? airAboveRoof : computeCeilingVoxel(y, scale, h, secH, seaLevel, g, bId, treeCanopyBottom, treeTop, hasTrunk,
                                        bedrockId, fluidIsLava);
                            } else {
                                int bottomY = mode == HorizonStyles.MODE_FLOATING
                                        ? (secondaryHeights != null ? secH : Math.max(this.minY, h - DEFAULT_END_UNDERSIDE))
                                        : Integer.MIN_VALUE;
                                voxel = computeOpenVoxel(y, scale, h, minNeighborH, bottomY, seaLevel, hasFluid, mode == HorizonStyles.MODE_FLOATING,
                                        g, bId, treeCanopyBottom, treeTop, hasTrunk,
                                        deepslateId, terracottaOrange, terracottaRed, terracottaYellow, terracottaPlain,
                                        litAir, darkAir);
                            }
                            if (!Mapper.isAir(voxel)) {
                                nonEmpty = true;
                            }
                            if (data[cellIdx] != voxel) {
                                data[cellIdx] = voxel;
                                changed = true;
                            }
                        }
                    }
                }
                if (changed) {
                    engine.markDirty(section, WorldEngine.UPDATE_TYPE_BLOCK_BIT, 0x3F);
                }
                // Seed ONLY direct unlinked children (1 level down, no recursion):
                // - Closes octree gaps around spawn immediately at every pass (L4->L3, L3->L2, L2->L1, L1->L0).
                // - Unlinked L3/L2/L1 children keep nonEmptyChildren == 0, so the next finer Horizon pass (L3/L2/L1)
                //   cleanly overwrites them instead of freezing chunky L4/L3/L2 cubes inside L0.
                if (lvl > 0 && existingChildren != 0) {
                    this.seedUnlinkedChildren(engine, real, section, lvl, sx, sy, sz, data, existingChildren);
                }
                if (nonEmpty) {
                    writtenYs.add(sy);
                }
            }
        } finally {
            for (WorldSection sec : secs) {
                if (sec != null) {
                    sec.release();
                }
            }
        }
        return writtenYs;
    }

    /**
     * When real/Vanilla chunks were already ingested before this coarse horizon section was written, the parent
     * section already has {@code existingChildren != 0}, so Voxy hides it and renders only linked children. Seed and
     * link every missing solid direct child octant (0..7, 1 level down only, no recursion) while strictly skipping the
     * columns of real chunks. Around those, L0 sections get this pass's detail too: there is no finer pass for them.
     */
    private void seedUnlinkedChildren(
            WorldEngine engine, RealChunks real, WorldSection parent, int parentLvl, int px, int py, int pz,
            long[] parentData, byte existingChildren) {
        int childLvl = parentLvl - 1;
        boolean anyLinked = false;
        for (int q = 0; q < 4; q++) {
            int ox = q & 1;
            int oz = (q >> 1) & 1;
            int cx = (px << 1) | ox;
            int cz = (pz << 1) | oz;

            boolean[] existingCol = real.columnsOf(childLvl, cx, cz);
            if (RealChunks.all(existingCol)) {
                continue;
            }

            for (int oy = 0; oy < 2; oy++) {
                int childIdx = q | (oy << 2);
                int cy = (py << 1) | oy;
                long childKey = WorldEngine.getWorldSectionId(childLvl, cx, cy, cz);
                boolean alreadyLinked = (existingChildren & (1 << childIdx)) != 0;
                boolean upgradeSeeded = alreadyLinked && (childLvl == 0 || isSeeded(engine, childKey));
                if (alreadyLinked && !upgradeSeeded) {
                    continue;
                }
                if (!alreadyLinked && !hasSolidInOctantUnmasked(parentData, ox << 4, oy << 4, oz << 4, existingCol)) {
                    continue;
                }
                WorldSection child = engine.acquire(childLvl, cx, cy, cz);
                try {
                    long[] dst = child._unsafeGetRawDataArray();
                    boolean readyToLink = false;
                    boolean emptiedL0 = false;
                    synchronized (sectionLock(childLvl, cx, cy, cz)) {
                        if (upgradeSeeded) {
                            int delta = replaceMaskedColumnsDelta(parentData, ox << 4, oy << 4, oz << 4, dst, existingCol);
                            if (delta != UNCHANGED) {
                                boolean l0StateChanged = false;
                                if (childLvl == 0 && delta != 0) {
                                    child.addNonEmptyBlockCount(delta);
                                    l0StateChanged = child.updateLvl0State();
                                    emptiedL0 = l0StateChanged && child.getNonEmptyChildren() == 0;
                                }
                                engine.markDirty(child, WorldEngine.UPDATE_TYPE_BLOCK_BIT
                                        | (l0StateChanged ? WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0), 0x3F);
                            }
                        } else {
                            if (child.getNonEmptyChildren() == 0 && !hasAnySolid(dst)) {
                                int addedNonAir = upsampleMaskedColumnsCount(parentData, ox << 4, oy << 4, oz << 4, dst, existingCol);
                                if (addedNonAir > 0) {
                                    boolean l0StateChanged = false;
                                    if (childLvl == 0) {
                                        child.addNonEmptyBlockCount(addedNonAir);
                                        l0StateChanged = child.updateLvl0State();
                                    }
                                    if (childLvl > 0) {
                                        markSeeded(engine, child.key);
                                    }
                                    engine.markDirty(child, WorldEngine.UPDATE_TYPE_BLOCK_BIT
                                            | (l0StateChanged ? WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0), 0x3F);
                                }
                            }
                            readyToLink = childLvl > 0 ? hasAnySolid(dst) : child.getNonEmptyChildren() != 0;
                        }
                    }
                    if (!alreadyLinked && readyToLink
                            && ((CoarseWorldSection) (Object) parent).lodgen$markChildNonEmpty(childIdx) != 0) {
                        anyLinked = true;
                    } else if (alreadyLinked && emptiedL0
                            && ((CoarseWorldSection) (Object) parent).lodgen$clearChildNonEmpty(childIdx) != 0) {
                        anyLinked = true;
                    }
                } finally {
                    child.release();
                }
            }
        }
        if (anyLinked) {
            engine.markDirty(parent, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT, 0);
        }
    }

    private static boolean hasAnySolid(long[] data) {
        for (int i = 0; i < data.length; i++) {
            if (!Mapper.isAir(data[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSolidInOctantUnmasked(long[] src, int ox, int oy, int oz, boolean @Nullable [] existingCol) {
        for (int pz = 0; pz < 16; pz++) {
            int dz0 = pz << 1;
            int srcZ = (oz + pz) << 5;
            for (int px = 0; px < 16; px++) {
                int dx0 = px << 1;
                if (existingCol != null
                        && existingCol[(dz0 << 5) | dx0]
                        && existingCol[(dz0 << 5) | (dx0 + 1)]
                        && existingCol[((dz0 + 1) << 5) | dx0]
                        && existingCol[((dz0 + 1) << 5) | (dx0 + 1)]) {
                    continue;
                }
                int srcXZ = srcZ | (ox + px);
                for (int py = 0; py < 16; py++) {
                    if (!Mapper.isAir(src[((oy + py) << 10) | srcXZ])) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Replaces all unmasked columns of a previously Horizon-seeded sibling section, returning {@code newNonAir - oldNonAir}, or {@link #UNCHANGED}. */
    private static int replaceMaskedColumnsDelta(
            long[] src, int ox, int oy, int oz, long[] dst, boolean @Nullable [] existingCol) {
        int delta = 0;
        boolean changed = false;
        for (int dz = 0; dz < 32; dz++) {
            int srcZ = (oz + (dz >> 1)) << 5;
            int dstZ = dz << 5;
            for (int dx = 0; dx < 32; dx++) {
                int dstXZ = dstZ | dx;
                if (existingCol != null && existingCol[dstXZ]) {
                    continue;
                }
                int srcXZ = srcZ | (ox + (dx >> 1));
                for (int py = 0; py < 16; py++) {
                    long v = src[((oy + py) << 10) | srcXZ];
                    int newSolid = Mapper.isAir(v) ? 0 : 1;
                    int dy0 = (py << 1) << 10;
                    int i0 = dy0 | dstXZ;
                    int i1 = (dy0 + 1024) | dstXZ;
                    int oldSolid0 = Mapper.isAir(dst[i0]) ? 0 : 1;
                    int oldSolid1 = Mapper.isAir(dst[i1]) ? 0 : 1;
                    changed |= dst[i0] != v || dst[i1] != v;
                    dst[i0] = v;
                    dst[i1] = v;
                    delta += (newSolid - oldSolid0) + (newSolid - oldSolid1);
                }
            }
        }
        return changed ? delta : UNCHANGED;
    }

    private static int upsampleMaskedColumnsCount(
            long[] src, int ox, int oy, int oz, long[] dst, boolean @Nullable [] existingCol) {
        int addedNonAir = 0;
        for (int dz = 0; dz < 32; dz++) {
            int srcZ = (oz + (dz >> 1)) << 5;
            int dstZ = dz << 5;
            for (int dx = 0; dx < 32; dx++) {
                int dstXZ = dstZ | dx;
                if (existingCol != null && existingCol[dstXZ]) {
                    continue;
                }
                int srcXZ = srcZ | (ox + (dx >> 1));
                boolean srcColSolid = false;
                for (int py = 0; py < 16; py++) {
                    if (!Mapper.isAir(src[((oy + py) << 10) | srcXZ])) {
                        srcColSolid = true;
                        break;
                    }
                }
                if (!srcColSolid) {
                    continue;
                }
                for (int py = 0; py < 16; py++) {
                    long v = src[((oy + py) << 10) | srcXZ];
                    int dy0 = (py << 1) << 10;
                    dst[dy0 | dstXZ] = v;
                    dst[(dy0 + 1024) | dstXZ] = v;
                    if (!Mapper.isAir(v)) {
                        addedNonAir += 2;
                    }
                }
            }
        }
        return addedNonAir;
    }

    private static boolean columnHasSolid(long[] dst, int dx, int dz) {
        int xz = (dz << 5) | dx;
        for (int dy = 0; dy < 32; dy++) {
            if (!Mapper.isAir(dst[(dy << 10) | xz])) {
                return true;
            }
        }
        return false;
    }

    /** Rejects steep cliffs so trees do not cling to near-vertical mountain walls */
    private static boolean isSteep(int[] heights, int vx, int vz, int scale) {
        if (scale >= 8) {
            return false;
        }
        int center = heights[(vz << 5) | vx];
        int maxDrop = Math.max(6, scale * 3);
        if (vx > 0 && Math.abs(heights[(vz << 5) | (vx - 1)] - center) > maxDrop) {
            return true;
        }
        if (vx < 31 && Math.abs(heights[(vz << 5) | (vx + 1)] - center) > maxDrop) {
            return true;
        }
        if (vz > 0 && Math.abs(heights[((vz - 1) << 5) | vx] - center) > maxDrop) {
            return true;
        }
        return vz < 31 && Math.abs(heights[((vz + 1) << 5) | vx] - center) > maxDrop;
    }

    private static int minNeighborHeight(int[] heights, int vx, int vz, int h) {
        int min = h;
        if (vx > 0) {
            min = Math.min(min, heights[(vz << 5) | (vx - 1)]);
        }
        if (vx < 31) {
            min = Math.min(min, heights[(vz << 5) | (vx + 1)]);
        }
        if (vz > 0) {
            min = Math.min(min, heights[((vz - 1) << 5) | vx]);
        }
        if (vz < 31) {
            min = Math.min(min, heights[((vz + 1) << 5) | vx]);
        }
        return min;
    }

    private long computeOpenVoxel(
            int y, int scale, int h, int minNeighborH, int bottomY, int seaLevel, boolean hasFluid, boolean floating,
            Ground g, int biomeId, int treeCanopyBottom, int treeTop, boolean hasTrunk,
            int deepslateId, int terracottaOrange, int terracottaRed, int terracottaYellow, int terracottaPlain,
            long litAir, long darkAir) {
        int voxelTop = y + scale;
        boolean underwater = hasFluid && h < seaLevel;
        int half = scale >> 1;
        // Round to nearest voxel boundary so adjacent LOD levels (L4/L3/L2/L1/L0) align vertically without stepped gaps
        int effH = (h + half) & ~(scale - 1);
        if (floating) {
            int alignedBottom = bottomY & ~(scale - 1);
            effH = Math.max(alignedBottom + scale, effH);
        }
        int effSea = (seaLevel + half) & ~(scale - 1);
        int effTreeCanopyBottom = treeTop > h ? Math.max(effH, (treeCanopyBottom + half) & ~(scale - 1)) : effH;
        int effTreeTop = treeTop > h ? Math.max(effTreeCanopyBottom + scale, (treeTop + half) & ~(scale - 1)) : effH;

        if (y >= Math.max(effTreeTop, hasFluid ? effSea : effH)) {
            return litAir;
        }
        if (floating && voxelTop <= bottomY) {
            return litAir;
        }

        if (y >= effH && !underwater) {
            if (y >= effTreeCanopyBottom && y < effTreeTop) {
                return Mapper.composeMappingId((byte) 15, g.leavesBlock, biomeId);
            }
            if (hasTrunk && y < effTreeCanopyBottom) {
                return Mapper.composeMappingId((byte) 14, g.trunkBlock, biomeId);
            }
            return litAir;
        }

        if (underwater && y < effSea && voxelTop >= effSea) {
            int block = g.frozenWater ? g.iceBlock : g.fluidBlock;
            return Mapper.composeMappingId((byte) 15, block, biomeId);
        }
        if (y >= effH && hasFluid && y < effSea) {
            int sky = Math.clamp(15 - ((effSea - voxelTop) >> 2), 4, 15);
            return Mapper.composeMappingId((byte) sky, g.fluidBlock, biomeId);
        }

        int block;
        byte light;
        if (voxelTop >= effH) {
            int top = h >= g.highElevationY ? g.highTopBlock : g.topBlock;
            block = underwater ? g.underwaterBlock : top;
            int sky = underwater ? Math.clamp(14 - ((seaLevel - h) >> 2), 3, 14) : 15;
            light = (byte) sky;
        } else if (voxelTop >= effH - Math.max(FILLER_DEPTH, scale)) {
            if (g.badlands) {
                block = badlandsBand(y, terracottaOrange, terracottaRed, terracottaYellow, terracottaPlain);
            } else {
                block = underwater ? g.underwaterBlock : g.fillerBlock;
            }
            light = (byte) (underwater ? 4 : 8);
        } else {
            if (g.badlands && y > seaLevel - 4) {
                block = badlandsBand(y, terracottaOrange, terracottaRed, terracottaYellow, terracottaPlain);
            } else {
                block = !floating && y < 0 ? deepslateId : g.deepBlock;
            }
            // Keep exposed cliff walls & shallow sub-surface faces naturally lit instead of pitch black
            if (voxelTop > minNeighborH) {
                light = (byte) (underwater ? 5 : 12);
            } else if (voxelTop >= effH - scale * 4) {
                light = (byte) (underwater ? 4 : 8);
            } else {
                light = 0;
            }
        }
        return Mapper.composeMappingId(light, block, biomeId);
    }

    /** Nether / ceiling dimension voxel: bedrock floor/roof, open cavern with lava + ambient light, solid walls */
    private long computeCeilingVoxel(
            int y, int scale, int floorY, int ceilingY, int seaLevel, Ground g, int biomeId,
            int treeCanopyBottom, int treeTop, boolean hasTrunk, int bedrockId, boolean fluidIsLava) {
        int voxelTop = y + scale;
        if (y < this.minY + BEDROCK_THICKNESS || voxelTop > this.roofY - BEDROCK_THICKNESS + 1) {
            return Mapper.composeMappingId((byte) 0, bedrockId, biomeId);
        }
        boolean hasCavern = ceilingY > floorY;
        if (!hasCavern) {
            return Mapper.composeMappingId((byte) 0, g.deepBlock, biomeId);
        }
        // Open cavern span [floorY, ceilingY)
        if (y >= floorY && y < ceilingY) {
            // Lava / fluid ocean up to seaLevel
            if (y < seaLevel) {
                byte light = (byte) (fluidIsLava ? 15 << 4 : 10);
                return Mapper.composeMappingId(light, g.fluidBlock, biomeId);
            }
            // Nether fungi / trees standing on dry cavern floor
            if (y >= treeCanopyBottom && y < treeTop) {
                return Mapper.composeMappingId((byte) (10 << 4), g.leavesBlock, biomeId);
            }
            if (hasTrunk && y < treeCanopyBottom) {
                return Mapper.composeMappingId((byte) (9 << 4), g.trunkBlock, biomeId);
            }
            // Soft ambient block light inside cavern air so Voxy shades walls and ceilings visibly
            int distFromLava = Math.max(0, y - seaLevel);
            int blockLight = fluidIsLava ? Math.clamp(14 - (distFromLava >> 3), 6, 14) : 8;
            return Mapper.airWithLight((byte) (blockLight << 4));
        }
        // Solid cavern ceiling
        if (y >= ceilingY) {
            byte light = (byte) (y < ceilingY + scale ? (8 << 4) : 0);
            return Mapper.composeMappingId(light, g.deepBlock, biomeId);
        }
        // Solid cavern floor
        int block;
        byte light;
        if (voxelTop >= floorY) {
            block = floorY < seaLevel ? g.deepBlock : g.topBlock;
            int blockLight = fluidIsLava ? Math.clamp(14 - (Math.max(0, floorY - seaLevel) >> 3), 7, 14) : 8;
            light = (byte) (blockLight << 4);
        } else if (voxelTop >= floorY - Math.max(FILLER_DEPTH, scale)) {
            block = g.fillerBlock;
            light = (byte) (4 << 4);
        } else {
            block = g.deepBlock;
            light = 0;
        }
        return Mapper.composeMappingId(light, block, biomeId);
    }

    private static int badlandsBand(int y, int orange, int red, int yellow, int plain) {
        return switch (Math.floorMod(y >> 2, 6)) {
            case 0, 3 -> orange;
            case 1 -> yellow;
            case 4 -> red;
            default -> plain;
        };
    }

    /**
     * Deterministic procedural tree &amp; fungus silhouette generator for coarse LOD voxels.
     *
     * @return 0 for no tree on this column, else {@code offset | (thickness << 8) | (trunk ? 0x10000 : 0)}
     */
    private static int treeColumn(int wx, int wz, int scale, byte shape, int density, int baseHeight) {
        if (density <= 0) {
            return 0;
        }
        int cellShift = density < HorizonStyles.SPARSE_DENSITY ? 4 : 3; // 16x16 grid for sparse biomes, 8x8 for forests
        // At L4 (scale=16) and L3 (scale=8), a tree is a single canopy block: L4 scatters them proportional to biome
        // density, L3 puts them where L2 and L1 have their trees
        if (scale >= 8) {
            boolean tree;
            if (scale == 8) {
                int tcx = wx >> cellShift;
                int tcz = wz >> cellShift;
                long h = mix(tcx, tcz);
                tree = hasTree(h, tcx, tcz, cellShift, density)
                        && treeCenter(h >>> 8, tcx, cellShift) >> 3 == wx >> 3
                        && treeCenter(h >>> 14, tcz, cellShift) >> 3 == wz >> 3;
            } else {
                tree = (int) (mix(wx >> 4, wz >> 4) & 0xFF) < density;
            }
            return tree ? (shape == HorizonStyles.TREE_TALL ? scale * 2 : scale) << 8 : 0;
        }
        // At L1 (scale=2) and L2 (scale=4), evaluate a 2x2 neighborhood of jittered cells so tree canopies freely
        // cross cell boundaries without straight grid alleys, modulated by grove-scale density patches.
        int cellSize = 1 << cellShift;
        int cellMask = cellSize - 1;
        int vx = wx + (scale >> 1);
        int vz = wz + (scale >> 1);
        int cx = vx >> cellShift;
        int cz = vz >> cellShift;
        int nx = (vx & cellMask) < (cellSize >> 1) ? cx - 1 : cx + 1;
        int nz = (vz & cellMask) < (cellSize >> 1) ? cz - 1 : cz + 1;

        int bestResult = 0;
        int bestTop = -1;
        for (int i = 0; i < 4; i++) {
            int tcx = (i & 1) == 0 ? cx : nx;
            int tcz = (i & 2) == 0 ? cz : nz;
            int res = evalTreeCell(vx, vz, tcx, tcz, cellShift, scale, shape, density, baseHeight);
            if (res == 0) {
                continue;
            }
            int top = (res & 0xFF) + ((res >>> 8) & 0xFF);
            // Prefer trunks directly under the voxel, otherwise the highest canopy covering this column
            if ((res & 0x10000) != 0 && (bestResult & 0x10000) == 0) {
                bestResult = res;
                bestTop = top;
            } else if (((res & 0x10000) != 0 || (bestResult & 0x10000) == 0) && top > bestTop) {
                bestResult = res;
                bestTop = top;
            }
        }
        return bestResult;
    }

    private static boolean hasTree(long h, int tcx, int tcz, int cellShift, int density) {
        // Subtle grove-scale (~32x32 block) clustering breaks uniform orchard carpets into natural clearings & clumps
        long grove = mix(tcx >> 2, tcz >> 2);
        int groveDelta = (int) (grove & 0x3F) - 34; // [-34 .. +29]
        if (cellShift == 4) {
            // One cell per chunk: density is the trees per chunk, clustering keeps the average
            int chance = density * 1024 / HorizonStyles.SPARSE_DENSITY;
            return (int) (h >>> 32 & 0x3FF) < chance + chance * (groveDelta + 2) / 64;
        }
        return (int) (h & 0xFF) < Math.clamp(Math.min(220, density - 15) + groveDelta, 8, 235);
    }

    /** Full-cell jitter: canopies overlap neighbors seamlessly with zero grid rows */
    private static int treeCenter(long random, int cell, int cellShift) {
        return (cell << cellShift) + ((int) random & (1 << cellShift) - 1);
    }

    private static int evalTreeCell(
            int vx, int vz, int tcx, int tcz, int cellShift,
            int scale, byte shape, int density, int baseHeight) {
        long h = mix(tcx, tcz);
        if (!hasTree(h, tcx, tcz, cellShift, density)) {
            return 0;
        }
        int centerX = treeCenter(h >>> 8, tcx, cellShift);
        int centerZ = treeCenter(h >>> 14, tcz, cellShift);
        int dx = Math.abs(vx - centerX);
        int dz = Math.abs(vz - centerZ);
        int cheb = Math.max(dx, dz);
        int distSq = dx * dx + dz * dz;

        int radiusJitter = ((int) (h >>> 24) & 3) == 0 ? 1 : (((int) (h >>> 26) & 3) == 0 ? -1 : 0);
        int baseRadius = switch (shape) {
            case HorizonStyles.TREE_TALL, HorizonStyles.TREE_FLAT, HorizonStyles.TREE_BROAD -> 4;
            case HorizonStyles.TREE_FUNGUS -> 3;
            default -> 3;
        };
        int radius = Math.clamp(baseRadius + radiusJitter, 2, 5);
        if (cheb > radius) {
            return 0;
        }
        // Round off corners for organic silhouettes (except broad/flat canopies)
        if (shape != HorizonStyles.TREE_FLAT && shape != HorizonStyles.TREE_BROAD && distSq > radius * radius) {
            return 0;
        }

        boolean isTrunk = dx < scale && dz < scale;
        int jitter = (int) ((h >>> 20) & 3);
        int trunkH = Math.max(2, baseHeight - 1 + jitter);
        int canopyOffset;
        int canopyThickness;

        switch (shape) {
            case HorizonStyles.TREE_CONE -> {
                // Conifer: low starting skirt, tall pointed spire at the center
                canopyOffset = Math.max(2, trunkH / 2);
                int maxCone = Math.max(scale * 2, baseHeight + 4);
                canopyThickness = Math.max(scale, maxCone - cheb * 3);
            }
            case HorizonStyles.TREE_TALL -> {
                // Tall jungle / mega tree: high crown above tall trunk
                canopyOffset = Math.max(5, trunkH);
                canopyThickness = Math.max(scale, 7 - cheb);
            }
            case HorizonStyles.TREE_FLAT -> {
                // Savanna / acacia: wide flat umbrella crown
                canopyOffset = Math.max(3, trunkH);
                canopyThickness = Math.max(scale, cheb <= 2 ? 3 : 2);
            }
            case HorizonStyles.TREE_BROAD -> {
                // Dark oak / cherry / mangrove: wide dense dome
                canopyOffset = Math.max(2, trunkH - 1);
                canopyThickness = Math.max(scale, 6 - (cheb >> 1));
            }
            case HorizonStyles.TREE_FUNGUS -> {
                // Nether fungus / huge mushroom: domed cap with hollow-ish lower rim
                canopyOffset = Math.max(3, trunkH);
                canopyThickness = Math.max(scale, cheb == radius ? 3 : 4);
            }
            default -> {
                // Standard blob (oak, birch, generic modded trees)
                canopyOffset = Math.max(2, trunkH - 1);
                canopyThickness = Math.max(scale, 5 - cheb);
            }
        }
        // At L2 (scale=4), a 4x4 log pillar looks overly chunky from above; keep crowns lower and show trunks mainly at L1 or tall trees
        if (scale >= 4 && shape != HorizonStyles.TREE_TALL) {
            canopyOffset = Math.max(0, Math.min(2, canopyOffset - 2));
            isTrunk = false;
        }
        return (canopyOffset & 0xFF) | ((canopyThickness & 0xFF) << 8) | (isTrunk ? 0x10000 : 0);
    }

    private static long mix(int x, int z) {
        long h = (long) x * 0x9E3779B97F4A7C15L ^ (long) z * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 29;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 32;
        return h;
    }

    private Ground resolveGround(
            Mapper mapper,
            @Nullable HorizonStyles.DimensionStyles styles,
            byte mode,
            BlockState defaultBlock,
            int fluidId,
            int iceId,
            int stoneId,
            int x,
            int z,
            int height,
            int seaLevel,
            Holder<Biome> biome) {
        HorizonStyles.BiomeStyle style = styles != null ? styles.styleFor(biome) : null;
        if (style != null) {
            return new Ground(
                    this.blockId(mapper, style.topBlock()),
                    this.blockId(mapper, style.highTopBlock()),
                    style.highElevationY(),
                    this.blockId(mapper, style.fillerBlock()),
                    this.blockId(mapper, style.deepBlock()),
                    this.blockId(mapper, style.underwaterBlock()),
                    fluidId,
                    iceId,
                    this.blockId(mapper, style.trunkBlock()),
                    this.blockId(mapper, style.leavesBlock()),
                    style.treeShape(),
                    style.treeDensity(),
                    style.treeHeight(),
                    style.frozenWater(),
                    style.badlands());
        }
        return this.fallbackGround(mapper, mode, defaultBlock, fluidId, iceId, stoneId, x, z, height, seaLevel, biome);
    }

    /** Fallback when connecting to a server that has not sent HorizonStylesPayload yet */
    private Ground fallbackGround(
            Mapper mapper, byte mode, BlockState defaultBlock, int fluidId, int iceId, int stoneId,
            int x, int z, int height, int seaLevel, Holder<Biome> biome) {
        boolean end = mode == HorizonStyles.MODE_FLOATING || biome.is(BiomeTags.IS_END);
        boolean badlands = biome.is(BiomeTags.IS_BADLANDS);
        int surface = Math.max(height, this.minY);
        boolean snowy = mode == HorizonStyles.MODE_NORMAL && !end
                && biome.value().coldEnoughToSnow(new BlockPos(x, Math.max(surface, seaLevel), z), seaLevel);

        BlockState top = defaultBlock;
        BlockState filler = defaultBlock;
        BlockState deep = defaultBlock;
        if (mode == HorizonStyles.MODE_NORMAL && !end) {
            filler = Blocks.DIRT.defaultBlockState();
            deep = Blocks.STONE.defaultBlockState();
            if (badlands) {
                top = height > seaLevel + 24 ? Blocks.TERRACOTTA.defaultBlockState() : Blocks.RED_SAND.defaultBlockState();
                filler = Blocks.TERRACOTTA.defaultBlockState();
            } else if (biome.is(Biomes.DESERT) || biome.is(BiomeTags.IS_BEACH) && !snowy) {
                top = Blocks.SAND.defaultBlockState();
                filler = Blocks.SANDSTONE.defaultBlockState();
            } else if (snowy) {
                top = Blocks.SNOW_BLOCK.defaultBlockState();
            } else if (biome.is(Biomes.MUSHROOM_FIELDS)) {
                top = Blocks.MYCELIUM.defaultBlockState();
            } else {
                top = Blocks.GRASS_BLOCK.defaultBlockState();
            }
        }
        BlockState underwater = biome.is(BiomeTags.IS_DEEP_OCEAN) ? Blocks.GRAVEL.defaultBlockState() : Blocks.SAND.defaultBlockState();
        byte shape = HorizonStyles.TREE_NONE;
        int density = 0;
        int treeHeight = 5;
        BlockState trunk = Blocks.OAK_LOG.defaultBlockState();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        if (mode == HorizonStyles.MODE_NORMAL && !end) {
            if (biome.is(BiomeTags.IS_JUNGLE)) {
                shape = HorizonStyles.TREE_TALL;
                density = 220;
                treeHeight = 10;
                trunk = Blocks.JUNGLE_LOG.defaultBlockState();
                leaves = Blocks.JUNGLE_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_TAIGA)) {
                shape = HorizonStyles.TREE_CONE;
                density = 185;
                treeHeight = 7;
                trunk = Blocks.SPRUCE_LOG.defaultBlockState();
                leaves = Blocks.SPRUCE_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_SAVANNA)) {
                shape = HorizonStyles.TREE_FLAT;
                density = 95;
                treeHeight = 5;
                trunk = Blocks.ACACIA_LOG.defaultBlockState();
                leaves = Blocks.ACACIA_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_FOREST)) {
                shape = HorizonStyles.TREE_BLOB;
                density = 180;
            }
        }
        int topId = this.blockId(mapper, top);
        return new Ground(
                topId, topId, HorizonStyles.NO_HIGH_BAND,
                this.blockId(mapper, filler),
                deep == Blocks.STONE.defaultBlockState() ? stoneId : this.blockId(mapper, deep),
                this.blockId(mapper, underwater),
                fluidId, iceId,
                this.blockId(mapper, trunk),
                this.blockId(mapper, leaves),
                shape, density, treeHeight, snowy, badlands);
    }

    private MapperCache cacheFor(Mapper mapper) {
        MapperCache cache = this.mapperCache;
        if (cache != null && cache.mapper == mapper) {
            return cache;
        }
        cache = new MapperCache(mapper);
        this.mapperCache = cache;
        return cache;
    }

    private int blockId(Mapper mapper, BlockState state) {
        MapperCache cache = this.cacheFor(mapper);
        Integer id = cache.blockIds.get(state);
        if (id != null) {
            return id;
        }
        synchronized (cache) {
            id = cache.blockIds.get(state);
            if (id != null) {
                return id;
            }
            int mapped = mapper.getIdForBlockState(state);
            cache.blockIds.put(state, mapped);
            return mapped;
        }
    }

    private int biomeId(Mapper mapper, Holder<Biome> biome) {
        MapperCache cache = this.cacheFor(mapper);
        Integer id = cache.biomeIds.get(biome);
        if (id != null) {
            return id;
        }
        synchronized (cache) {
            id = cache.biomeIds.get(biome);
            if (id != null) {
                return id;
            }
            int mapped = mapper.getIdForBiome(biome);
            cache.biomeIds.put(biome, mapped);
            return mapped;
        }
    }
}
