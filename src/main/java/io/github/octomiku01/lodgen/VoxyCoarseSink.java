package io.github.octomiku01.lodgen;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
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
 * Preserves any octant that already has finer children (real LODs or player builds), and links coarse children into
 * their parent sections only after all sibling columns of a parent are written so no holes appear. Only loaded when
 * Voxy is installed.
 */
public final class VoxyCoarseSink implements CoarseSink {
    /** Active section count above which we yield briefly so Voxy's saver and mesher can catch up */
    private static final int MAX_ACTIVE_SECTIONS = 4096;
    private static final int FILLER_DEPTH = 3;
    private static final int END_UNDERSIDE = 20;

    private final Level level;
    private final WorldIdentifier world;
    private final int seaLevel;
    private final int minY;
    private final int maxY;
    private final boolean hasWater;
    private final Reference2IntOpenHashMap<BlockState> blockIds = new Reference2IntOpenHashMap<>();
    private final Object2IntOpenHashMap<Holder<Biome>> biomeIds = new Object2IntOpenHashMap<>();
    private @Nullable Mapper cachedMapper;

    private record Ground(
            int topBlock,
            int fillerBlock,
            int deepBlock,
            int underwaterBlock,
            int waterBlock,
            int iceBlock,
            int trunkBlock,
            int leavesBlock,
            byte treeStyle,
            boolean frozen,
            boolean end,
            boolean badlands) {
        static final byte TREE_NONE = 0;
        static final byte TREE_OAK = 1;
        static final byte TREE_SPRUCE = 2;
        static final byte TREE_JUNGLE = 3;
        static final byte TREE_ACACIA = 4;
        static final byte TREE_SPARSE = 5;
    }

    private VoxyCoarseSink(Level level, WorldIdentifier world) {
        this.level = level;
        this.world = world;
        this.seaLevel = level.getSeaLevel();
        this.minY = level.getMinY();
        this.maxY = level.getMaxY();
        this.hasWater = this.seaLevel > this.minY;
        this.blockIds.defaultReturnValue(-1);
        this.biomeIds.defaultReturnValue(-1);
    }

    public static @Nullable VoxyCoarseSink create(Level level) {
        WorldIdentifier world = WorldIdentifier.of(level);
        return world == null ? null : new VoxyCoarseSink(level, world);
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
        IntArrayList[] written = new IntArrayList[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            CoarseSink.Column col = columns.get(i);
            IntArrayList ys = this.writeColumn(lvl, col.sx(), col.sz(), col.heights(), col.biomes());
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

    /**
     * Builds and writes all vertical {@link WorldSection}s at {@code (lvl, sx, *, sz)} from a 32 x 32 column grid.
     *
     * @param heights 32 x 32 ground heights (index {@code vx + vz * 32})
     * @param biomes  32 x 32 biomes (index {@code vx + vz * 32})
     * @return the section Y coordinates that received non-empty voxels (empty if Voxy was not ready or all void), or
     *         {@code null} if Voxy is not ready yet
     */
    public @Nullable IntArrayList writeColumn(int lvl, int sx, int sz, int[] heights, Holder<Biome>[] biomes) {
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
            if (mapper != this.cachedMapper) {
                this.cachedMapper = mapper;
                this.blockIds.clear();
                this.biomeIds.clear();
            }
            return this.writeColumnLocked(engine, mapper, lvl, sx, sz, heights, biomes);
        } finally {
            engine.releaseRef();
        }
    }

    /**
     * Atomically marks the written coarse child sections at {@code (childLvl, cx, sy, cz)} as non-empty in their parent
     * sections at {@code childLvl + 1}, bubbling up to {@link WorldEngine#MAX_LOD_LAYER} if a parent goes from 0 to
     * non-zero. Call only after all 4 horizontal sibling columns of the parent have been written.
     */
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

    private IntArrayList writeColumnLocked(WorldEngine engine, Mapper mapper, int lvl, int sx, int sz, int[] heights, Holder<Biome>[] biomes) {
        int scale = 1 << lvl;
        int sectionShift = lvl + 5;
        int sectionBlocks = 32 << lvl;
        int originX = sx << sectionShift;
        int originZ = sz << sectionShift;

        Ground[] ground = new Ground[1024];
        int[] biomeMapped = new int[1024];
        int lowest = Integer.MAX_VALUE;
        int highest = Integer.MIN_VALUE;
        boolean anySolid = false;

        int stoneId = this.blockId(mapper, Blocks.STONE.defaultBlockState());
        int deepslateId = this.blockId(mapper, Blocks.DEEPSLATE.defaultBlockState());
        int waterId = this.blockId(mapper, Blocks.WATER.defaultBlockState());
        int iceId = this.blockId(mapper, Blocks.ICE.defaultBlockState());
        int terracottaOrange = this.blockId(mapper, Blocks.DYED_TERRACOTTA.orange().defaultBlockState());
        int terracottaRed = this.blockId(mapper, Blocks.DYED_TERRACOTTA.red().defaultBlockState());
        int terracottaYellow = this.blockId(mapper, Blocks.DYED_TERRACOTTA.yellow().defaultBlockState());
        int terracottaPlain = this.blockId(mapper, Blocks.TERRACOTTA.defaultBlockState());

        for (int vz = 0; vz < 32; vz++) {
            int wx = originX;
            int wz = originZ + (vz << lvl) + (scale >> 1);
            int row = vz << 5;
            for (int vx = 0; vx < 32; vx++) {
                int idx = row + vx;
                int h = heights[idx];
                Holder<Biome> biome = biomes[idx];
                biomeMapped[idx] = this.biomeId(mapper, biome);
                if (h <= this.minY) {
                    continue;
                }
                anySolid = true;
                Ground g = this.ground(mapper, wx + (vx << lvl) + (scale >> 1), wz, h, biome, waterId, iceId, stoneId);
                ground[idx] = g;
                int floor = g.end ? Math.max(this.minY, h - END_UNDERSIDE) : Math.min(h - scale * 2, this.seaLevel - scale * 2);
                lowest = Math.min(lowest, floor);
                int top = Math.max(h, this.hasWater ? this.seaLevel : h);
                if (g.treeStyle != Ground.TREE_NONE) {
                    top += Math.max(12, scale * 2);
                }
                highest = Math.max(highest, top);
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

        for (int sy = minSy; sy <= maxSy; sy++) {
            int baseY = sy << sectionShift;
            WorldSection section = engine.acquire(lvl, sx, sy, sz);
            boolean nonEmpty = false;
            try {
                byte existingChildren = section.getNonEmptyChildren();
                if ((existingChildren & 0xFF) == 0xFF) {
                    // All 8 child octants already hold finer data: preserve completely
                    writtenYs.add(sy);
                    continue;
                }
                long[] data = section._unsafeGetRawDataArray();
                boolean changed = false;

                for (int vz = 0; vz < 32; vz++) {
                    int octZ = (vz >> 4) << 1;
                    int wz = originZ + (vz << lvl);
                    int row = vz << 5;
                    for (int vx = 0; vx < 32; vx++) {
                        int octXZ = ((vx >> 4) & 1) | octZ;
                        int idx2d = row + vx;
                        int h = heights[idx2d];
                        Ground g = ground[idx2d];
                        int bId = biomeMapped[idx2d];

                        // Tree column parameters computed once per (vx, vz)
                        int treeTop = h;
                        int treeCanopyBottom = h;
                        boolean hasTrunk = false;
                        if (g != null && g.treeStyle != Ground.TREE_NONE && (!this.hasWater || h >= this.seaLevel)) {
                            int wx = originX + (vx << lvl);
                            int treeInfo = treeColumn(wx, wz, scale, g.treeStyle);
                            if (treeInfo != 0) {
                                int canopyOffset = treeInfo & 0xFF;
                                int canopyThickness = (treeInfo >>> 8) & 0xFF;
                                hasTrunk = (treeInfo & 0x10000) != 0;
                                treeCanopyBottom = h + canopyOffset;
                                treeTop = treeCanopyBottom + canopyThickness;
                            }
                        }

                        for (int vy = 0; vy < 32; vy++) {
                            int childBit = 1 << (octXZ | ((vy >> 4) << 2));
                            int cellIdx = (vy << 10) | (vz << 5) | vx;
                            if ((existingChildren & childBit) != 0) {
                                if (!Mapper.isAir(data[cellIdx])) {
                                    nonEmpty = true;
                                }
                                continue;
                            }
                            int y = baseY + (vy << lvl);
                            long voxel;
                            if (g == null) {
                                voxel = litAir;
                            } else {
                                voxel = computeVoxel(y, scale, h, g, bId, treeCanopyBottom, treeTop, hasTrunk,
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
            } finally {
                section.release();
            }
            if (nonEmpty) {
                writtenYs.add(sy);
            }
        }
        return writtenYs;
    }

    private long computeVoxel(int y, int scale, int h, Ground g, int biomeId, int treeCanopyBottom, int treeTop,
            boolean hasTrunk, int deepslateId, int terracottaOrange, int terracottaRed, int terracottaYellow,
            int terracottaPlain, long litAir, long darkAir) {
        int voxelTop = y + scale;
        boolean underwater = this.hasWater && h < this.seaLevel;

        // Above everything: daylight air (needed so Voxy shades surface faces brightly)
        if (y >= Math.max(treeTop, this.hasWater ? this.seaLevel : h)) {
            return litAir;
        }

        // End island underside: void below the island crust
        if (g.end && voxelTop <= h - END_UNDERSIDE) {
            return litAir;
        }

        // Tree canopy / trunk above solid ground
        if (y >= h && !underwater) {
            if (y >= treeCanopyBottom && y < treeTop) {
                return Mapper.composeMappingId((byte) 15, g.leavesBlock, biomeId);
            }
            if (hasTrunk && y < treeCanopyBottom) {
                return Mapper.composeMappingId((byte) 14, g.trunkBlock, biomeId);
            }
            return litAir;
        }

        // Water / ice surface: keep rivers and shallow oceans visibly blue even on coarse L3/L4 voxels
        if (underwater && y < this.seaLevel && voxelTop >= this.seaLevel) {
            int block = g.frozen ? g.iceBlock : g.waterBlock;
            return Mapper.composeMappingId((byte) 15, block, biomeId);
        }

        // Water column between ocean floor and sea level
        if (y >= h && this.hasWater && y < this.seaLevel) {
            int sky = Math.clamp(15 - ((this.seaLevel - voxelTop) >> 2), 4, 15);
            return Mapper.composeMappingId((byte) sky, g.waterBlock, biomeId);
        }

        // Solid ground: top layer, filler layer, deep layer
        int block;
        byte light;
        if (voxelTop >= h) {
            block = underwater ? g.underwaterBlock : g.topBlock;
            int sky = underwater ? Math.clamp(14 - ((this.seaLevel - h) >> 2), 3, 14) : 15;
            light = (byte) sky;
        } else if (voxelTop >= h - Math.max(FILLER_DEPTH, scale)) {
            if (g.badlands) {
                block = badlandsBand(y, terracottaOrange, terracottaRed, terracottaYellow, terracottaPlain);
            } else {
                block = underwater ? g.underwaterBlock : g.fillerBlock;
            }
            light = (byte) (underwater ? 4 : 8);
        } else {
            if (g.badlands && y > this.seaLevel - 4) {
                block = badlandsBand(y, terracottaOrange, terracottaRed, terracottaYellow, terracottaPlain);
            } else {
                block = !g.end && y < 0 ? deepslateId : g.deepBlock;
            }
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
     * Deterministic procedural tree canopy and trunk height for coarse voxels.
     *
     * @return 0 for no tree on this column, else {@code offset | (thickness << 8) | (trunk ? 0x10000 : 0)}
     */
    private static int treeColumn(int wx, int wz, int scale, byte style) {
        // At L4 (scale=16) and L3 (scale=8), place textured canopy voxels directly above forested terrain
        if (scale >= 8) {
            long h = mix(wx >> 4, wz >> 4);
            int chance = style == Ground.TREE_SPARSE ? 70 : style == Ground.TREE_JUNGLE ? 215 : 175;
            if ((h & 0xFF) >= chance) {
                return 0;
            }
            int thickness = scale;
            return 0 | (thickness << 8);
        }
        // At L1 (scale=2) and L2 (scale=4), place spaced trees with trunks + shaped canopies
        int cellShift = style == Ground.TREE_SPARSE ? 4 : 3; // 16x16 cell for sparse, 8x8 for dense forests
        int cellSize = 1 << cellShift;
        int cx = wx >> cellShift;
        int cz = wz >> cellShift;
        long h = mix(cx, cz);
        int threshold = switch (style) {
            case Ground.TREE_JUNGLE -> 225;
            case Ground.TREE_SPRUCE, Ground.TREE_OAK -> 185;
            case Ground.TREE_ACACIA -> 115;
            default -> 95;
        };
        if ((h & 0xFF) >= threshold) {
            return 0;
        }
        int centerX = (cx << cellShift) + 2 + (int) ((h >>> 8) & (cellSize - 5));
        int centerZ = (cz << cellShift) + 2 + (int) ((h >>> 12) & (cellSize - 5));
        int dx = Math.abs((wx + (scale >> 1)) - centerX);
        int dz = Math.abs((wz + (scale >> 1)) - centerZ);
        int dist = Math.max(dx, dz);
        int radius = style == Ground.TREE_JUNGLE ? 4 : style == Ground.TREE_ACACIA ? 4 : 3;
        if (dist > radius || (dx == radius && dz == radius && style != Ground.TREE_ACACIA)) {
            return 0;
        }
        boolean isTrunk = dx < scale && dz < scale;
        int trunkHeight = switch (style) {
            case Ground.TREE_JUNGLE -> 6 + (int) ((h >>> 16) & 7);
            case Ground.TREE_SPRUCE -> 3 + (int) ((h >>> 16) & 3);
            case Ground.TREE_ACACIA -> 4 + (int) ((h >>> 16) & 3);
            default -> 3 + (int) ((h >>> 16) & 3);
        };
        int canopyThickness = switch (style) {
            case Ground.TREE_SPRUCE -> Math.max(scale, 8 - dist * 2);
            case Ground.TREE_JUNGLE -> Math.max(scale, 6 - dist);
            case Ground.TREE_ACACIA -> Math.max(scale, 3);
            default -> Math.max(scale, 5 - dist);
        };
        return trunkHeight | (canopyThickness << 8) | (isTrunk ? 0x10000 : 0);
    }

    private static long mix(int x, int z) {
        long h = (long) x * 0x9E3779B97F4A7C15L ^ (long) z * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 29;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 32;
        return h;
    }

    private Ground ground(Mapper mapper, int x, int z, int height, Holder<Biome> biome, int waterId, int iceId, int stoneId) {
        boolean end = biome.is(BiomeTags.IS_END);
        boolean badlands = biome.is(BiomeTags.IS_BADLANDS);
        int surface = Math.max(height, this.minY);
        boolean snowy = !end && biome.value().coldEnoughToSnow(new BlockPos(x, Math.max(surface, this.seaLevel), z), this.seaLevel);

        BlockState top;
        BlockState filler = Blocks.DIRT.defaultBlockState();
        BlockState deep = Blocks.STONE.defaultBlockState();

        if (end) {
            top = Blocks.END_STONE.defaultBlockState();
            filler = Blocks.END_STONE.defaultBlockState();
            deep = Blocks.END_STONE.defaultBlockState();
        } else if (badlands) {
            top = height > this.seaLevel + 24 ? Blocks.TERRACOTTA.defaultBlockState() : Blocks.RED_SAND.defaultBlockState();
            filler = Blocks.TERRACOTTA.defaultBlockState();
        } else if (biome.is(Biomes.DESERT) || biome.is(BiomeTags.IS_BEACH) && !snowy) {
            top = Blocks.SAND.defaultBlockState();
            filler = Blocks.SANDSTONE.defaultBlockState();
        } else if (biome.is(Biomes.ICE_SPIKES) || biome.is(Biomes.FROZEN_PEAKS)) {
            top = Blocks.PACKED_ICE.defaultBlockState();
            filler = Blocks.SNOW_BLOCK.defaultBlockState();
        } else if (biome.is(Biomes.STONY_SHORE) || biome.is(Biomes.STONY_PEAKS)) {
            top = Blocks.STONE.defaultBlockState();
            filler = Blocks.STONE.defaultBlockState();
        } else if (snowy) {
            top = Blocks.SNOW_BLOCK.defaultBlockState();
        } else if (biome.is(Biomes.MUSHROOM_FIELDS)) {
            top = Blocks.MYCELIUM.defaultBlockState();
        } else if (biome.is(Biomes.OLD_GROWTH_PINE_TAIGA) || biome.is(Biomes.OLD_GROWTH_SPRUCE_TAIGA)) {
            top = Blocks.PODZOL.defaultBlockState();
        } else if (biome.is(Biomes.MANGROVE_SWAMP)) {
            top = Blocks.MUD.defaultBlockState();
            filler = Blocks.MUD.defaultBlockState();
        } else if (biome.is(BiomeTags.IS_MOUNTAIN) && height > this.seaLevel + 70) {
            top = Blocks.STONE.defaultBlockState();
            filler = Blocks.STONE.defaultBlockState();
        } else {
            top = Blocks.GRASS_BLOCK.defaultBlockState();
        }

        BlockState underwater = biome.is(BiomeTags.IS_DEEP_OCEAN) ? Blocks.GRAVEL.defaultBlockState()
                : biome.is(Biomes.SWAMP) || biome.is(Biomes.MANGROVE_SWAMP) ? Blocks.CLAY.defaultBlockState()
                : Blocks.SAND.defaultBlockState();

        byte treeStyle = Ground.TREE_NONE;
        BlockState trunk = Blocks.OAK_LOG.defaultBlockState();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();

        if (!end && (!biome.is(BiomeTags.IS_MOUNTAIN) || height < this.seaLevel + 60)) {
            if (biome.is(Biomes.CHERRY_GROVE)) {
                treeStyle = Ground.TREE_OAK;
                trunk = Blocks.CHERRY_LOG.defaultBlockState();
                leaves = Blocks.CHERRY_LEAVES.defaultBlockState();
            } else if (biome.is(Biomes.PALE_GARDEN)) {
                treeStyle = Ground.TREE_OAK;
                trunk = Blocks.PALE_OAK_LOG.defaultBlockState();
                leaves = Blocks.PALE_OAK_LEAVES.defaultBlockState();
            } else if (biome.is(Biomes.DARK_FOREST)) {
                treeStyle = Ground.TREE_OAK;
                trunk = Blocks.DARK_OAK_LOG.defaultBlockState();
                leaves = Blocks.DARK_OAK_LEAVES.defaultBlockState();
            } else if (biome.is(Biomes.BIRCH_FOREST) || biome.is(Biomes.OLD_GROWTH_BIRCH_FOREST)) {
                treeStyle = Ground.TREE_OAK;
                trunk = Blocks.BIRCH_LOG.defaultBlockState();
                leaves = Blocks.BIRCH_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_JUNGLE)) {
                treeStyle = Ground.TREE_JUNGLE;
                trunk = Blocks.JUNGLE_LOG.defaultBlockState();
                leaves = Blocks.JUNGLE_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_TAIGA) || biome.is(Biomes.GROVE)) {
                treeStyle = Ground.TREE_SPRUCE;
                trunk = Blocks.SPRUCE_LOG.defaultBlockState();
                leaves = Blocks.SPRUCE_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_SAVANNA)) {
                treeStyle = Ground.TREE_ACACIA;
                trunk = Blocks.ACACIA_LOG.defaultBlockState();
                leaves = Blocks.ACACIA_LEAVES.defaultBlockState();
            } else if (biome.is(Biomes.MANGROVE_SWAMP)) {
                treeStyle = Ground.TREE_OAK;
                trunk = Blocks.MANGROVE_LOG.defaultBlockState();
                leaves = Blocks.MANGROVE_LEAVES.defaultBlockState();
            } else if (biome.is(BiomeTags.IS_FOREST) || biome.is(Biomes.SWAMP)) {
                treeStyle = Ground.TREE_OAK;
            } else if (biome.is(Biomes.WOODED_BADLANDS) && height > this.seaLevel + 24) {
                treeStyle = Ground.TREE_SPARSE;
            }
        }

        return new Ground(
                this.blockId(mapper, top),
                this.blockId(mapper, filler),
                deep == Blocks.STONE.defaultBlockState() ? stoneId : this.blockId(mapper, deep),
                this.blockId(mapper, underwater),
                waterId,
                iceId,
                this.blockId(mapper, trunk),
                this.blockId(mapper, leaves),
                treeStyle,
                snowy,
                end,
                badlands);
    }

    private int blockId(Mapper mapper, BlockState state) {
        int id = this.blockIds.getInt(state);
        if (id < 0) {
            id = mapper.getIdForBlockState(state);
            this.blockIds.put(state, id);
        }
        return id;
    }

    private int biomeId(Mapper mapper, Holder<Biome> biome) {
        int id = this.biomeIds.getInt(biome);
        if (id < 0) {
            id = mapper.getIdForBiome(biome);
            this.biomeIds.put(biome, id);
        }
        return id;
    }
}
