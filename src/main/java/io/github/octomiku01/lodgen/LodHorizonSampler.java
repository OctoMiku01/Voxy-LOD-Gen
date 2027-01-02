package io.github.octomiku01.lodgen;

import io.github.octomiku01.lodgen.mixin.RangeChoiceAccessor;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.jetbrains.annotations.Nullable;

/**
 * Samples ground height, optional underside/ceiling height, and biome directly from the world generator's noise
 * without running chunk generation (MC 26.2 version).
 * <p>
 * Optimizes MC 26.2's legacy {@link DensityFunction} graph by:
 * <ul>
 * <li>Reusing a zero-allocation mutable {@link DensityFunction.FunctionContext} per probe.</li>
 * <li>Rewriting {@code FlatCache}/{@code Cache2D} and {@code EndIslandDensityFunction} nodes with a fast 2D column
 *     cache, and stripping {@code Interpolated}/{@code CacheAllInCell} overhead on cell-aligned probes.</li>
 * <li>Supporting Normal (Overworld), Floating (End/Aether underside), and Ceiling (Nether cavern) modes.</li>
 * </ul>
 */
final class LodHorizonSampler {
    record Grid(int[] heights, @Nullable int[] secondaryHeights, Holder<Biome>[] biomes) {
    }

    private static final double END_VOID_THRESHOLD = -0.84375;
    private static final int VANILLA_END_HEIGHT = 128;

    private static final class MutableContext implements DensityFunction.FunctionContext {
        int x;
        int y;
        int z;

        MutableContext set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
            return this;
        }

        @Override
        public int blockX() {
            return this.x;
        }

        @Override
        public int blockY() {
            return this.y;
        }

        @Override
        public int blockZ() {
            return this.z;
        }
    }

    /** Direct-mapped 4096-slot 2D column cache for Y-independent DensityFunctions (FlatCache / Cache2D / EndIslands) */
    private static final class Cache2DFunction implements DensityFunction.SimpleFunction {
        private static final int MASK = 4095;
        private final DensityFunction wrapped;
        private final long[] keys = new long[4096];
        private final double[] values = new double[4096];

        Cache2DFunction(DensityFunction wrapped) {
            this.wrapped = wrapped;
            Arrays.fill(this.keys, Long.MIN_VALUE);
        }

        @Override
        public double compute(FunctionContext ctx) {
            int x = ctx.blockX();
            int z = ctx.blockZ();
            long key = ((long) x & 0xFFFFFFFFL) | ((long) z << 32);
            int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 52) & MASK;
            if (this.keys[slot] == key) {
                return this.values[slot];
            }
            double val = this.wrapped.compute(ctx);
            this.keys[slot] = key;
            this.values[slot] = val;
            return val;
        }

        @Override
        public double minValue() {
            return this.wrapped.minValue();
        }

        @Override
        public double maxValue() {
            return this.wrapped.maxValue();
        }

        @Override
        public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return this.wrapped.codec();
        }
    }

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final BiomeSource biomes;
    private final byte mode;
    private final Estimate estimate;
    private final int minY;
    private final int maxY;
    private final int seaLevel;
    private final int cellXz;
    private final int cellY;
    private final @Nullable DensityFunction quickSurface;
    /** Terrain without caves, for normal dimensions */
    private final @Nullable DensityFunction terrainDensity;
    /** Full density, for the undersides of floating islands and the Nether's caverns */
    private final @Nullable DensityFunction fastDensity;
    private final @Nullable DensityFunction endIslandField;
    private final MutableContext ctx = new MutableContext();

    private final Holder<Biome>[] recentBiomes = CoarseSink.newBiomes(1024);
    private final long[] recentBiomeKeys = new long[1024];
    private final boolean[] recentSpanKnown = new boolean[1024];
    private final long[] recentSpanKeys = new long[1024];
    private final int[] recentSpans = new int[2048];

    LodHorizonSampler(ServerLevel level, Estimate estimate) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        this.randomState = level.getChunkSource().randomState();
        this.biomes = this.generator.getBiomeSource();
        this.mode = HorizonStyles.detectMode(level);
        this.estimate = estimate;
        if (this.generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            NoiseSettings noiseSettings = settings.noiseSettings().clampToHeightAccessor(level);
            this.minY = noiseSettings.minY();
            this.maxY = noiseSettings.minY() + noiseSettings.height() - 1;
            this.seaLevel = settings.seaLevel();
            this.cellXz = Math.max(1, noiseSettings.getCellWidth());
            this.cellY = Math.max(1, noiseSettings.getCellHeight());
            Map<DensityFunction, DensityFunction> memo = new IdentityHashMap<>();
            Map<DensityFunction, Cache2DFunction> caches2D = new HashMap<>();
            DensityFunction.Visitor optimizer = fn -> optimizeNode(fn, memo, caches2D);
            DensityFunction finalDensity = this.randomState.router().finalDensity();
            DensityFunction rawSurface = this.randomState.router().preliminarySurfaceLevel();
            this.fastDensity = safeOptimize(finalDensity, optimizer);
            this.terrainDensity = this.mode == HorizonStyles.MODE_NORMAL ? safeOptimize(stripCaves(finalDensity, rawSurface), optimizer) : this.fastDensity;
            boolean trivialSurface = rawSurface == DensityFunctions.zero() || rawSurface.minValue() == rawSurface.maxValue();
            this.quickSurface = this.mode == HorizonStyles.MODE_NORMAL && !trivialSurface ? safeOptimize(rawSurface, optimizer) : null;
            DensityFunction erosion = this.randomState.router().erosion();
            // Only where the islands are the game's own: mods with a higher End also have land beyond that field
            boolean hasEndIsland = this.mode == HorizonStyles.MODE_FLOATING && noiseSettings.height() <= VANILLA_END_HEIGHT
                    && containsEndIsland(erosion);
            this.endIslandField = hasEndIsland ? safeOptimize(erosion, optimizer) : null;
        } else {
            this.minY = level.getMinY();
            this.maxY = level.getMaxY();
            this.seaLevel = level.getSeaLevel();
            this.cellXz = 4;
            this.cellY = 8;
            this.quickSurface = null;
            this.terrainDensity = null;
            this.fastDensity = null;
            this.endIslandField = null;
        }
    }

    /**
     * Vanilla's density is {@code min(terrain with caves, noodle caves)}, and it carves the other caves into the terrain
     * with {@code range_choice(terrain, ..1.56, min(terrain, entrances), max(caves, pillars))}. Only the terrain itself is
     * left: a cave entrance would be a hole as wide as a voxel, down to the cave's floor.
     */
    private static DensityFunction stripCaves(DensityFunction finalDensity, DensityFunction surfaceLevel) {
        DensityFunction terrain = extractTerrainDensity(finalDensity, surfaceLevel);
        // Before the caches are replaced: those are only equal to themselves
        Map<DensityFunction, DensityFunction> memo = new IdentityHashMap<>();
        return safeOptimize(terrain, fn -> memo.computeIfAbsent(fn, node -> {
            if (node instanceof RangeChoiceAccessor choice && choice.lodgen$maxExclusive() > 0.0
                    && choice.lodgen$whenInRange() instanceof DensityFunctions.TwoArgumentSimpleFunction min
                    && min.type() == DensityFunctions.TwoArgumentSimpleFunction.Type.MIN
                    && (min.argument1().equals(choice.lodgen$input()) || min.argument2().equals(choice.lodgen$input()))) {
                return choice.lodgen$input();
            }
            return node;
        }));
    }

    /**
     * Unwraps cache/clamp/add wrappers to locate the outer {@code min(terrain, caves)} noodle-cave cut, falling back
     * to {@code preliminarySurfaceLevel}'s inner {@code FindTopSurface.density()} when present (matching 26.3).
     */
    private static DensityFunction extractTerrainDensity(DensityFunction finalDensity, DensityFunction surfaceLevel) {
        DensityFunction cur = unwrapSimple(finalDensity);
        for (int depth = 0; depth < 4; depth++) {
            if (cur instanceof DensityFunctions.TwoArgumentSimpleFunction bin) {
                if (bin.type() == DensityFunctions.TwoArgumentSimpleFunction.Type.MIN) {
                    if (isTrivial(bin.argument1()) && !isTrivial(bin.argument2())) {
                        return bin.argument2();
                    }
                    return bin.argument1();
                }
                if (bin.type() == DensityFunctions.TwoArgumentSimpleFunction.Type.ADD) {
                    cur = unwrapSimple(isTrivial(bin.argument1()) && !isTrivial(bin.argument2()) ? bin.argument2() : bin.argument1());
                    continue;
                }
            }
            break;
        }
        DensityFunction surf = unwrapSimple(surfaceLevel);
        if ("FindTopSurface".equals(surf.getClass().getSimpleName())) {
            DensityFunction inner = invokeDensityAccessor(surf, "density");
            if (inner != null) {
                return inner;
            }
        }
        return finalDensity;
    }

    private static boolean isTrivial(DensityFunction fn) {
        return fn == DensityFunctions.zero() || fn.minValue() == fn.maxValue();
    }

    private static DensityFunction unwrapSimple(DensityFunction fn) {
        DensityFunction current = fn;
        for (int depth = 0; depth < 8; depth++) {
            if (current instanceof DensityFunctions.MarkerOrMarked marker) {
                current = marker.wrapped();
            } else if ("Clamp".equals(current.getClass().getSimpleName())) {
                DensityFunction inner = invokeDensityAccessor(current, "input");
                if (inner == null) {
                    break;
                }
                current = inner;
            } else {
                break;
            }
        }
        return current;
    }

    private static @Nullable DensityFunction invokeDensityAccessor(DensityFunction fn, String methodName) {
        try {
            java.lang.reflect.Method method = fn.getClass().getDeclaredMethod(methodName);
            method.setAccessible(true);
            return method.invoke(fn) instanceof DensityFunction inner ? inner : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static DensityFunction optimizeNode(DensityFunction fn, Map<DensityFunction, DensityFunction> memo,
            Map<DensityFunction, Cache2DFunction> caches2D) {
        DensityFunction existing = memo.get(fn);
        if (existing != null) {
            return existing;
        }
        DensityFunction result = fn;
        if (fn instanceof DensityFunctions.MarkerOrMarked marker) {
            String typeName = String.valueOf(marker.type()).toLowerCase(Locale.ROOT);
            if (typeName.contains("interpolated") || typeName.contains("cacheallincell") || typeName.contains("cacheonce")) {
                result = marker.wrapped();
            } else if (typeName.contains("flatcache") || typeName.contains("cache2d")) {
                // Deduplicate identical 2D caches across spline branches by wrapped subgraph (each Cache2DFunction holds 64 KiB)
                result = caches2D.computeIfAbsent(marker.wrapped(), Cache2DFunction::new);
            }
        } else if (fn.getClass().getSimpleName().contains("EndIsland")) {
            result = caches2D.computeIfAbsent(fn, Cache2DFunction::new);
        }
        memo.put(fn, result);
        return result;
    }

    private static DensityFunction safeOptimize(DensityFunction fn, DensityFunction.Visitor optimizer) {
        try {
            return fn.mapAll(optimizer);
        } catch (RuntimeException e) {
            return fn;
        }
    }

    private static boolean containsEndIsland(DensityFunction fn) {
        boolean[] found = new boolean[1];
        try {
            fn.mapAll(node -> {
                if (node.getClass().getSimpleName().contains("EndIsland")) {
                    found[0] = true;
                }
                return node;
            });
        } catch (RuntimeException ignored) {
        }
        return found[0];
    }

    byte mode() {
        return this.mode;
    }

    Grid sampleGrid(int originX, int originZ, int step, int size) {
        return this.sampleGrid(originX, originZ, step, size, null);
    }

    /** Heights at the corners of noise cells that are known already */
    interface KnownHeights {
        int UNKNOWN = Integer.MIN_VALUE;

        int at(int blockX, int blockZ);
    }

    /** Whether a grid with this step holds the height at the noise cell corner each of its columns starts at */
    boolean holdsCellCorners(int step) {
        return this.mode == HorizonStyles.MODE_NORMAL && this.fastDensity != null && step == this.cellXz;
    }

    Grid sampleGrid(int originX, int originZ, int step, int size, @Nullable KnownHeights known) {
        if (this.mode == HorizonStyles.MODE_FLOATING) {
            return this.sampleFloatingGrid(originX, originZ, step, size);
        }
        if (this.mode == HorizonStyles.MODE_CEILING) {
            return this.sampleCeilingGrid(originX, originZ, step, size);
        }
        return this.sampleNormalGrid(originX, originZ, step, size, known);
    }

    private Grid sampleNormalGrid(int originX, int originZ, int step, int size, @Nullable KnownHeights known) {
        int count = size * size;
        int[] gridHeights = new int[count];
        Holder<Biome>[] gridBiomes = CoarseSink.newBiomes(count);
        if (this.fastDensity != null && step < this.cellXz && (this.cellXz % step) == 0 && (size * step) % this.cellXz == 0) {
            int ratio = this.cellXz / step;
            int cells = (size * step) / this.cellXz;
            int corners = cells + 1;
            int[] cornerH = new int[corners * corners];
            for (int cz = 0; cz < corners; cz++) {
                int z = originZ + cz * this.cellXz;
                int row = cz * corners;
                for (int cx = 0; cx < corners; cx++) {
                    int x = originX + cx * this.cellXz;
                    int height = known == null ? KnownHeights.UNKNOWN : known.at(x, z);
                    cornerH[row + cx] = height != KnownHeights.UNKNOWN ? height : this.normalHeight(x, z, step);
                }
            }
            int half = step >> 1;
            for (int vz = 0; vz < size; vz++) {
                int cz = vz / ratio;
                float fz = ((vz % ratio) * step + half) / (float) this.cellXz;
                int wz = originZ + vz * step + half;
                int row = vz * size;
                int cRow0 = cz * corners;
                int cRow1 = (cz + 1) * corners;
                for (int vx = 0; vx < size; vx++) {
                    int cx = vx / ratio;
                    float fx = ((vx % ratio) * step + half) / (float) this.cellXz;
                    int nw = cornerH[cRow0 + cx];
                    int ne = cornerH[cRow0 + cx + 1];
                    int sw = cornerH[cRow1 + cx];
                    int se = cornerH[cRow1 + cx + 1];
                    int height;
                    if (Math.min(Math.min(nw, ne), Math.min(sw, se)) <= this.minY) {
                        height = cornerH[(cz + Math.round(fz)) * corners + cx + Math.round(fx)];
                    } else {
                        float top = nw * (1.0F - fx) + ne * fx;
                        float bottom = sw * (1.0F - fx) + se * fx;
                        height = Math.round(top * (1.0F - fz) + bottom * fz);
                    }
                    int wx = originX + vx * step + half;
                    int surface = Math.max(height, this.minY);
                    gridHeights[row + vx] = height;
                    gridBiomes[row + vx] = this.biomeAt(wx, surface, wz);
                }
            }
            return new Grid(gridHeights, null, gridBiomes);
        }
        int half = step >> 1;
        for (int vz = 0; vz < size; vz++) {
            int z = originZ + vz * step + half;
            int row = vz * size;
            for (int vx = 0; vx < size; vx++) {
                int x = originX + vx * step + half;
                int height = this.normalHeight(x, z, step);
                int surface = Math.max(height, this.minY);
                gridHeights[row + vx] = height;
                gridBiomes[row + vx] = this.biomeAt(x, surface, z);
            }
        }
        return new Grid(gridHeights, null, gridBiomes);
    }

    private Grid sampleFloatingGrid(int originX, int originZ, int step, int size) {
        int count = size * size;
        int[] tops = new int[count];
        int[] bottoms = new int[count];
        Holder<Biome>[] gridBiomes = CoarseSink.newBiomes(count);
        int[] span = new int[2];
        int half = step >> 1;
        for (int vz = 0; vz < size; vz++) {
            int z = originZ + vz * step + half;
            int row = vz * size;
            for (int vx = 0; vx < size; vx++) {
                int x = originX + vx * step + half;
                this.cellSpan(x, z, span);
                int top = span[0];
                int bottom = span[1];
                tops[row + vx] = top;
                bottoms[row + vx] = bottom;
                int sampleY = top > this.minY ? top : Math.max(this.minY, 64);
                gridBiomes[row + vx] = this.biomeAt(x, sampleY, z);
            }
        }
        return new Grid(tops, bottoms, gridBiomes);
    }

    private Grid sampleCeilingGrid(int originX, int originZ, int step, int size) {
        int count = size * size;
        int[] floors = new int[count];
        int[] ceilings = new int[count];
        Holder<Biome>[] gridBiomes = CoarseSink.newBiomes(count);
        int[] span = new int[2];
        int half = step >> 1;
        for (int vz = 0; vz < size; vz++) {
            int z = originZ + vz * step + half;
            int row = vz * size;
            for (int vx = 0; vx < size; vx++) {
                int x = originX + vx * step + half;
                this.cellSpan(x, z, span);
                int floor = span[0];
                int ceiling = span[1];
                floors[row + vx] = floor;
                ceilings[row + vx] = ceiling;
                int sampleY = ceiling > floor ? Math.clamp(floor + 2, this.minY, this.maxY) : Math.clamp(this.seaLevel + 4, this.minY, this.maxY);
                gridBiomes[row + vx] = this.biomeAt(x, sampleY, z);
            }
        }
        return new Grid(floors, ceilings, gridBiomes);
    }

    /** Biomes are stored per 4 x 4 x 4 blocks, so neighbouring columns of L1 mostly ask for the same one */
    private Holder<Biome> biomeAt(int x, int y, int z) {
        int quartX = QuartPos.fromBlock(x);
        int quartY = QuartPos.fromBlock(y);
        int quartZ = QuartPos.fromBlock(z);
        int slot = quartX & 31 | (quartZ & 31) << 5;
        long key = BlockPos.asLong(quartX, quartY, quartZ);
        Holder<Biome> biome = this.recentBiomes[slot];
        if (biome == null || this.recentBiomeKeys[slot] != key) {
            biome = this.biomes.getNoiseBiome(quartX, quartY, quartZ, this.randomState.sampler());
            this.recentBiomes[slot] = biome;
            this.recentBiomeKeys[slot] = key;
        }
        return biome;
    }

    /** The span of an island or a cavern is that of its noise cell, which covers several columns of a fine grid */
    private void cellSpan(int x, int z, int[] out) {
        int cellX = Math.floorDiv(x, this.cellXz);
        int cellZ = Math.floorDiv(z, this.cellXz);
        int slot = cellX & 31 | (cellZ & 31) << 5;
        long key = ChunkPos.pack(cellX, cellZ);
        if (this.fastDensity != null && this.recentSpanKnown[slot] && this.recentSpanKeys[slot] == key) {
            out[0] = this.recentSpans[2 * slot];
            out[1] = this.recentSpans[2 * slot + 1];
            return;
        }
        if (this.mode == HorizonStyles.MODE_FLOATING) {
            this.floatingSpan(x, z, out);
        } else {
            this.ceilingCavernSpan(x, z, out);
        }
        this.recentSpanKnown[slot] = true;
        this.recentSpanKeys[slot] = key;
        this.recentSpans[2 * slot] = out[0];
        this.recentSpans[2 * slot + 1] = out[1];
    }

    private int normalHeight(int x, int z, int step) {
        if (this.fastDensity == null) {
            return this.generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, this.level, this.randomState);
        }
        if (step == this.cellXz) {
            // The exact height is taken at the corner of the cell, so the hint has to be from there as well
            x = Math.floorDiv(x, this.cellXz) * this.cellXz;
            z = Math.floorDiv(z, this.cellXz) * this.cellXz;
        }
        if (this.quickSurface != null) {
            int quick = (int) Math.round(this.quickSurface.compute(this.ctx.set(x, 0, z)));
            // Only allow the 2D shortcut at L4 (step >= 16) after spatially diverse calibration;
            // L1..L3 always use exact 3D probing (guided by quick + upperMargin) so they align seamlessly with L0 chunks.
            if (step >= 16) {
                int offset = this.estimate.offset(step);
                if (offset != Estimate.UNKNOWN) {
                    return Math.clamp(quick + offset, this.minY, this.maxY + 1);
                }
            }
            int exact = this.exactNoiseHeight(x, z, quick);
            // Count at most one sample per 128x128 cell so near-first L1/L2 passes cannot bias calibration around spawn
            if ((x & 127) == 0 && (z & 127) == 0) {
                this.estimate.learn(exact - quick);
            }
            return exact;
        }
        return this.exactNoiseHeight(x, z, Integer.MIN_VALUE);
    }

    private double terrain(int x, int y, int z) {
        return this.terrainDensity.compute(this.ctx.set(x, y, z));
    }

    private double density(int x, int y, int z) {
        return this.fastDensity.compute(this.ctx.set(x, y, z));
    }

    private void floatingSpan(int x, int z, int[] out) {
        if (this.fastDensity == null) {
            int h = this.generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, this.level, this.randomState);
            out[0] = h;
            out[1] = h > this.minY ? Math.max(this.minY, h - 20) : this.minY;
            return;
        }
        int sx = Math.floorDiv(x, this.cellXz) * this.cellXz;
        int sz = Math.floorDiv(z, this.cellXz) * this.cellXz;
        if (this.endIslandField != null && this.endIslandField.compute(this.ctx.set(sx, 0, sz)) <= END_VOID_THRESHOLD) {
            out[0] = this.minY;
            out[1] = this.minY;
            return;
        }
        int topCap = this.maxY;
        int alignedMaxY = Math.floorDiv(topCap, this.cellY) * this.cellY;
        int alignedMinY = Math.floorDiv(this.minY, this.cellY) * this.cellY;
        int stride = this.cellY;

        double prevD = this.density(sx, alignedMaxY, sz);
        int prevY = alignedMaxY;
        int solidY = Integer.MIN_VALUE;
        double solidD = 0.0;
        if (prevD > 0.0) {
            solidY = alignedMaxY;
            solidD = prevD;
        } else {
            for (int y = alignedMaxY - stride; y >= alignedMinY; y -= stride) {
                double d = this.density(sx, y, sz);
                if (d > 0.0) {
                    solidY = y;
                    solidD = d;
                    break;
                }
                prevY = y;
                prevD = d;
            }
            if (solidY == Integer.MIN_VALUE && prevY > alignedMinY) {
                double d = this.density(sx, alignedMinY, sz);
                if (d > 0.0) {
                    solidY = alignedMinY;
                    solidD = d;
                }
            }
        }
        if (solidY == Integer.MIN_VALUE) {
            out[0] = this.minY;
            out[1] = this.minY;
            return;
        }

        int topY = solidY == alignedMaxY ? topCap + 1 : this.refineTop(sx, sz, solidY, solidD, prevY, prevD);
        int lastSolidY = solidY;
        double lastSolidD = solidD;
        int bottomY = this.minY;
        for (int y = solidY - this.cellY; y >= alignedMinY; y -= this.cellY) {
            double d = this.density(sx, y, sz);
            if (d <= 0.0) {
                double span = lastSolidD - d;
                bottomY = span <= 0.0 ? lastSolidY : Math.clamp(y + (int) Math.round((lastSolidY - y) * (-d / span)), this.minY, topY);
                break;
            }
            lastSolidY = y;
            lastSolidD = d;
        }
        out[0] = topY;
        out[1] = Math.min(bottomY, topY - 1);
    }

    private void ceilingCavernSpan(int x, int z, int[] out) {
        if (this.fastDensity == null) {
            out[0] = this.minY;
            out[1] = this.minY;
            return;
        }
        int sx = Math.floorDiv(x, this.cellXz) * this.cellXz;
        int sz = Math.floorDiv(z, this.cellXz) * this.cellXz;
        int stepY = this.cellY;
        int lowLimit = Math.floorDiv(this.minY + stepY, stepY) * stepY;
        int highLimit = Math.floorDiv(this.maxY - stepY, stepY) * stepY;

        boolean inAir = false;
        int runStartY = lowLimit;
        double runStartSolidD = 1.0;
        double runStartAirD = 0.0;

        int bestFloor = this.minY;
        int bestCeiling = this.minY;
        int bestScore = Integer.MIN_VALUE;

        int prevY = lowLimit;
        double prevD = this.density(sx, lowLimit, sz);
        if (prevD <= 0.0) {
            inAir = true;
            runStartY = lowLimit;
            runStartSolidD = 1.0;
            runStartAirD = prevD;
        }

        for (int y = lowLimit + stepY; y <= highLimit; y += stepY) {
            double d = this.density(sx, y, sz);
            if (!inAir && d <= 0.0) {
                inAir = true;
                runStartY = y;
                runStartSolidD = prevD;
                runStartAirD = d;
            } else if (inAir && d > 0.0) {
                int floor = interpolateCrossing(runStartY - stepY, runStartSolidD, runStartY, runStartAirD);
                int ceiling = interpolateCrossing(prevY, prevD, y, d);
                int score = scoreCavernSpan(floor, ceiling);
                if (score > bestScore) {
                    bestScore = score;
                    bestFloor = floor;
                    bestCeiling = ceiling;
                }
                inAir = false;
            }
            prevY = y;
            prevD = d;
        }
        if (inAir) {
            int floor = interpolateCrossing(runStartY - stepY, runStartSolidD, runStartY, runStartAirD);
            int ceiling = highLimit;
            int score = scoreCavernSpan(floor, ceiling);
            if (score > bestScore) {
                bestFloor = floor;
                bestCeiling = ceiling;
            }
        }
        if (bestCeiling - bestFloor < 3) {
            out[0] = this.minY;
            out[1] = this.minY;
        } else {
            out[0] = Math.clamp(bestFloor, this.minY, this.maxY);
            out[1] = Math.clamp(bestCeiling, bestFloor, this.maxY);
        }
    }

    private int scoreCavernSpan(int floor, int ceiling) {
        int height = ceiling - floor;
        if (height < 3) {
            return Integer.MIN_VALUE;
        }
        int bonus = 0;
        if (floor <= this.seaLevel + 8 && ceiling >= this.seaLevel + 4) {
            bonus += 1000;
        } else if (floor >= this.seaLevel && floor <= this.seaLevel + 48) {
            bonus += 500;
        }
        return bonus + height;
    }

    private int interpolateCrossing(int y0, double d0, int y1, double d1) {
        double denom = d0 - d1;
        if (Math.abs(denom) < 1e-6) {
            return (y0 + y1) >> 1;
        }
        double t = Math.clamp(d0 / denom, 0.0, 1.0);
        return Math.clamp(y0 + (int) Math.round((y1 - y0) * t), this.minY, this.maxY + 1);
    }

    private int exactNoiseHeight(int x, int z, int quickHint) {
        int sx = Math.floorDiv(x, this.cellXz) * this.cellXz;
        int sz = Math.floorDiv(z, this.cellXz) * this.cellXz;
        int alignedMaxY = Math.floorDiv(this.maxY, this.cellY) * this.cellY;
        int alignedMinY = Math.floorDiv(this.minY, this.cellY) * this.cellY;
        int stride = this.cellY * 2;

        int startY = alignedMaxY;
        if (quickHint != Integer.MIN_VALUE) {
            int margin = this.estimate.upperMargin();
            if (margin != Estimate.UNKNOWN) {
                int candidate = Math.floorDiv(quickHint + margin, this.cellY) * this.cellY;
                if (candidate < alignedMaxY) {
                    startY = Math.max(alignedMinY, candidate);
                }
            }
        }

        double aboveDensity = this.terrain(sx, startY, sz);
        while (aboveDensity > 0.0 && startY < alignedMaxY) {
            startY = Math.min(alignedMaxY, startY + stride * 2);
            aboveDensity = this.terrain(sx, startY, sz);
        }
        if (aboveDensity > 0.0) {
            return this.maxY + 1;
        }

        int prevY = startY;
        for (int y = startY - stride; y >= alignedMinY; y -= stride) {
            double d = this.terrain(sx, y, sz);
            if (d > 0.0) {
                return this.refineTop(sx, sz, y, d, prevY, aboveDensity);
            }
            prevY = y;
            aboveDensity = d;
        }
        if (prevY > alignedMinY) {
            double d = this.terrain(sx, alignedMinY, sz);
            if (d > 0.0) {
                return this.refineTop(sx, sz, alignedMinY, d, prevY, aboveDensity);
            }
        }
        return this.minY;
    }

    private int refineTop(int sx, int sz, int lowY, double lowD, int highY, double highD) {
        if (highY - lowY > this.cellY) {
            int midY = lowY + this.cellY;
            double midD = this.terrain(sx, midY, sz);
            if (midD > 0.0) {
                lowY = midY;
                lowD = midD;
            } else {
                highY = midY;
                highD = midD;
            }
        }
        double span = lowD - highD;
        if (span <= 0.0) {
            return lowY + 1;
        }
        int surface = lowY + (int) Math.round((highY - lowY) * (lowD / span)) + 1;
        return Math.clamp(surface, this.minY, this.maxY + 1);
    }

    static final class Estimate {
        static final int UNKNOWN = Integer.MIN_VALUE;
        private static final int NEEDED = 128;
        private static final int FREEZE_AT = 512;
        private static final int COARSEST_STEP = 16;

        private long count;
        private double sum;
        private double sumSquares;
        private int maxPositive = Integer.MIN_VALUE;
        private volatile boolean frozen;
        private volatile int finestStep = -1;
        private volatile int cachedOffset = UNKNOWN;
        private volatile int cachedMargin = UNKNOWN;

        void learn(int difference) {
            if (this.frozen) {
                return;
            }
            synchronized (this) {
                if (this.frozen) {
                    return;
                }
                this.count++;
                this.sum += difference;
                this.sumSquares += (double) difference * difference;
                if (difference > this.maxPositive) {
                    this.maxPositive = difference;
                }
                if (this.count >= NEEDED) {
                    this.cachedMargin = Math.max(32, this.maxPositive + 32);
                }
                if (this.count >= FREEZE_AT) {
                    double mean = this.sum / this.count;
                    double spread = Math.sqrt(Math.max(0.0, this.sumSquares / this.count - mean * mean));
                    // Only trust direct 2D L4 heights when the 2D estimate stays tight across many biomes
                    int finest = spread <= 6.0 && Math.abs(mean) <= 10.0 ? COARSEST_STEP : 0;
                    this.cachedOffset = (int) Math.round(mean);
                    this.frozen = true;
                    this.finestStep = finest;
                    LodGen.LOGGER.info("Horizon: 2D surface estimate calibrated (offset {} blocks, spread {} blocks over {} samples): {}",
                            String.format(Locale.ROOT, "%.1f", mean), String.format(Locale.ROOT, "%.1f", spread), this.count,
                            finest == 0 ? "using fast 3D noise probing"
                                    : "used directly at step " + finest + "+ blocks");
                }
            }
        }

        int upperMargin() {
            return this.cachedMargin;
        }

        int offset(int step) {
            int finest = this.finestStep;
            return finest > 0 && step >= finest ? this.cachedOffset : UNKNOWN;
        }
    }
}
