package io.github.octomiku01.lodgen;

import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.EndIslandFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import org.jetbrains.annotations.Nullable;

/**
 * Samples ground height, optional underside/ceiling height, and biome directly from the world generator's noise
 * without running chunk generation.
 * <p>
 * Supports three dimension modes automatically:
 * <ul>
 * <li><b>Normal</b> (Overworld &amp; standard dimensions): extracts the cave-free terrain spine from
 *     {@code finalDensity} (so cave entrances do not create false holes), strips trilinear interpolation overhead on
 *     cell-aligned probes, and uses the calibrated 2D {@code chunkSurfaceLevel} fast path when accurate enough.</li>
 * <li><b>Floating</b> (End, Aether, floating-island dimensions): samples both island top and real underside Y.</li>
 * <li><b>Ceiling</b> (Nether &amp; roofed dimensions): finds the main open cavern floor and ceiling around
 *     {@code seaLevel}.</li>
 * </ul>
 * One instance per worker thread; the shared {@link Estimate} is thread-safe.
 */
final class LodHorizonSampler {
    /** A 32 x 32 grid of heights, optional secondary heights (underside/ceiling), and biomes */
    record Grid(int[] heights, @Nullable int[] secondaryHeights, Holder<Biome>[] biomes) {
    }

    /** The router refers to its functions by name, and those to others; what they are made of only shows once resolved */
    private static final DfRewriteRule RESOLVE_REFERENCES = new DfRewriteRule() {
        @Override
        public DensityFunction rewrite(DensityFunction fn) {
            DensityFunction resolved = INLINE_REFERENCE.rewrite(fn);
            return resolved != fn ? this.rewrite(resolved) : fn.rewriteChildren(this);
        }
    };

    private static final DfRewriteRule STRIP_INTERPOLATION = new DfRewriteRule() {
        @Override
        public DensityFunction rewrite(DensityFunction fn) {
            if (fn instanceof InterpolatedFunction interp) {
                return this.rewrite(interp.input());
            }
            return fn.rewriteChildren(this);
        }
    };

    /**
     * Vanilla carves the caves into the terrain with {@code range_choice(terrain, ..1.56, min(terrain, entrances), max(caves, pillars))}.
     * Only the terrain itself is left: a cave entrance would be a hole as wide as a voxel, down to the cave's floor.
     */
    private static final DfRewriteRule STRIP_CAVES = new DfRewriteRule() {
        @Override
        public DensityFunction rewrite(DensityFunction fn) {
            if (fn instanceof RangeChoiceFunction choice && choice.maxExclusive() > 0.0F
                    && choice.whenInRange() instanceof BinaryFunction bin && bin.type() == BinaryFunction.Type.MIN
                    && (bin.left().equals(choice.input()) || bin.right().equals(choice.input()))) {
                return this.rewrite(choice.input());
            }
            return fn.rewriteChildren(this);
        }
    };

    /** Vanilla End island field threshold below which no End stone generates */
    private static final float END_VOID_THRESHOLD = -0.84375F;
    private static final int VANILLA_END_HEIGHT = 128;

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final BiomeResolver biomes;
    private final byte mode;
    private final Estimate estimate;
    private final int minY;
    private final int maxY;
    private final int seaLevel;
    private final int cellXz;
    private final int cellY;
    private final @Nullable DensitySampler.Bound quickSurface;
    /** Cave-free terrain density with interpolation stripped (for cell-aligned normal probing) */
    private final @Nullable DensitySampler.Bound terrainDensity;
    /** Full density with interpolation stripped (for floating undersides & Nether caverns) */
    private final @Nullable DensitySampler.Bound fullDensity;
    /** End island 2D erosion field for instant void rejection in vanilla-like End dimensions */
    private final @Nullable DensitySampler.Bound endIslandField;

    private final Holder<Biome>[] recentBiomes = CoarseSink.newBiomes(1024);
    private final long[] recentBiomeKeys = new long[1024];
    private final boolean[] recentSpanKnown = new boolean[1024];
    private final long[] recentSpanKeys = new long[1024];
    private final int[] recentSpans = new int[2048];

    LodHorizonSampler(ServerLevel level, Estimate estimate) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        this.randomState = level.getChunkSource().randomState();
        this.mode = HorizonStyles.detectMode(level);
        this.estimate = estimate;
        if (this.generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            NoiseSettings noiseSettings = settings.noiseSettings().clampToHeightAccessor(level);
            this.minY = noiseSettings.minY();
            this.maxY = noiseSettings.minY() + noiseSettings.height() - 1;
            this.seaLevel = settings.seaLevel();
            NoiseRouter router = settings.noiseRouter();
            DensityFunction finalDensity = RESOLVE_REFERENCES.rewrite(router.finalDensity());
            DensityFunction surfaceLevel = RESOLVE_REFERENCES.rewrite(router.chunkSurfaceLevel());
            DensityFunction erosion = RESOLVE_REFERENCES.rewrite(router.erosion());
            int[] cell = detectCellSize(finalDensity);
            this.cellXz = cell[0];
            this.cellY = cell[1];
            SamplerContext ctx = SamplerContext.builder().enableCaches().build();
            DensitySamplerSet samplers = this.randomState.samplersWithContext(ctx);
            DensityFunction fullRawFn = STRIP_INTERPOLATION.rewrite(finalDensity);
            DensityFunction terrainFn = STRIP_CAVES.rewrite(extractTerrainDensity(finalDensity, surfaceLevel));
            DensityFunction terrainRawFn = STRIP_INTERPOLATION.rewrite(terrainFn);
            this.fullDensity = samplers.get(fullRawFn);
            this.terrainDensity = samplers.get(terrainRawFn);
            DensityFunction surfaceFn = unwrapSurface(surfaceLevel);
            this.quickSurface = this.mode == HorizonStyles.MODE_NORMAL && !isTrivial(surfaceFn) ? samplers.get(surfaceFn) : null;
            // Only where the islands are the game's own: mods with a higher End also have land beyond that field
            boolean hasEndIsland = this.mode == HorizonStyles.MODE_FLOATING && noiseSettings.height() <= VANILLA_END_HEIGHT
                    && containsEndIsland(erosion, 0);
            this.endIslandField = hasEndIsland ? samplers.get(STRIP_INTERPOLATION.rewrite(erosion)) : null;
            this.biomes = this.generator.getBiomeSource().createResolver(this.randomState.createClimateSampler(ctx));
        } else {
            this.minY = level.getMinY();
            this.maxY = level.getMaxY();
            this.seaLevel = level.getSeaLevel();
            this.cellXz = 4;
            this.cellY = 8;
            this.quickSurface = null;
            this.terrainDensity = null;
            this.fullDensity = null;
            this.endIslandField = null;
            this.biomes = this.generator.getBiomeSource().createUncachedResolver(this.randomState);
        }
    }

    byte mode() {
        return this.mode;
    }

    /**
     * Samples a {@code size} x {@code size} grid of columns starting at {@code (originX, originZ)} with {@code step}
     * blocks between adjacent columns (e.g. {@code size = 32, step = 1 << lodLevel} for a Voxy {@code WorldSection}).
     * Index is {@code vx + vz * size}.
     */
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
        return this.mode == HorizonStyles.MODE_NORMAL && this.terrainDensity != null && step == this.cellXz;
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
        if (this.terrainDensity != null && step < this.cellXz && (this.cellXz % step) == 0 && (size * step) % this.cellXz == 0) {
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

    /** Floating-island dimensions (End, The Aether): samples both top and real bottom Y of each column's island */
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

    /** Ceiling dimensions (Nether): samples floor and ceiling Y of the primary open cavern span around seaLevel */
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
            biome = this.biomes.getNoiseBiome(quartX, quartY, quartZ);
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
        if (this.fullDensity != null && this.recentSpanKnown[slot] && this.recentSpanKeys[slot] == key) {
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
        if (this.terrainDensity == null) {
            return this.generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, this.level, this.randomState);
        }
        if (step == this.cellXz) {
            // The exact height is taken at the corner of the cell, so the hint has to be from there as well
            x = Math.floorDiv(x, this.cellXz) * this.cellXz;
            z = Math.floorDiv(z, this.cellXz) * this.cellXz;
        }
        if (this.quickSurface != null) {
            int quick = Math.round(this.quickSurface.sampleValue(x, 0, z));
            // Only allow the 2D shortcut at L4 (step >= 16) after spatially diverse calibration;
            // L1..L3 always use exact 3D probing (guided by quick + upperMargin) so they align seamlessly with L0 chunks.
            if (step >= 16) {
                int offset = this.estimate.offset(step);
                if (offset != Estimate.UNKNOWN) {
                    return Math.clamp(quick + offset, this.minY, this.maxY + 1);
                }
            }
            int exact = this.exactNoiseHeight(this.terrainDensity, x, z, quick);
            // Count at most one sample per 128x128 cell so near-first L1/L2 passes cannot bias calibration around spawn
            if ((x & 127) == 0 && (z & 127) == 0) {
                this.estimate.learn(exact - quick);
            }
            return exact;
        }
        return this.exactNoiseHeight(this.terrainDensity, x, z, Integer.MIN_VALUE);
    }

    private void floatingSpan(int x, int z, int[] out) {
        if (this.fullDensity == null) {
            int h = this.generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, this.level, this.randomState);
            out[0] = h;
            out[1] = h > this.minY ? Math.max(this.minY, h - 20) : this.minY;
            return;
        }
        int sx = Math.floorDiv(x, this.cellXz) * this.cellXz;
        int sz = Math.floorDiv(z, this.cellXz) * this.cellXz;
        if (this.endIslandField != null && this.endIslandField.sampleValue(sx, 0, sz) <= END_VOID_THRESHOLD) {
            out[0] = this.minY;
            out[1] = this.minY;
            return;
        }
        int topCap = this.maxY;
        int alignedMaxY = Math.floorDiv(topCap, this.cellY) * this.cellY;
        int alignedMinY = Math.floorDiv(this.minY, this.cellY) * this.cellY;
        int stride = this.cellY;

        float prevD = this.fullDensity.sampleValue(sx, alignedMaxY, sz);
        int prevY = alignedMaxY;
        int solidY = Integer.MIN_VALUE;
        float solidD = 0.0F;
        if (prevD > 0.0F) {
            solidY = alignedMaxY;
            solidD = prevD;
        } else {
            for (int y = alignedMaxY - stride; y >= alignedMinY; y -= stride) {
                float d = this.fullDensity.sampleValue(sx, y, sz);
                if (d > 0.0F) {
                    solidY = y;
                    solidD = d;
                    break;
                }
                prevY = y;
                prevD = d;
            }
            if (solidY == Integer.MIN_VALUE && prevY > alignedMinY) {
                float d = this.fullDensity.sampleValue(sx, alignedMinY, sz);
                if (d > 0.0F) {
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

        int topY = solidY == alignedMaxY ? topCap + 1 : this.refineTop(this.fullDensity, sx, sz, solidY, solidD, prevY, prevD);
        // Scan downward from solidY to find the island's true underside
        int lastSolidY = solidY;
        float lastSolidD = solidD;
        int bottomY = this.minY;
        for (int y = solidY - this.cellY; y >= alignedMinY; y -= this.cellY) {
            float d = this.fullDensity.sampleValue(sx, y, sz);
            if (d <= 0.0F) {
                float span = lastSolidD - d;
                bottomY = span <= 0.0F ? lastSolidY : Math.clamp(y + Math.round((lastSolidY - y) * (-d / span)), this.minY, topY);
                break;
            }
            lastSolidY = y;
            lastSolidD = d;
        }
        out[0] = topY;
        out[1] = Math.min(bottomY, topY - 1);
    }

    /**
     * Scans a ceiling dimension column (e.g. Nether) for open cavern air runs and picks the main navigable cavern
     * (preferring spans covering or near {@code seaLevel}). Writes {@code [floorY, ceilingY]} into {@code out},
     * or {@code [minY, minY]} when the column is solid from bedrock to roof.
     */
    private void ceilingCavernSpan(int x, int z, int[] out) {
        if (this.fullDensity == null) {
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
        float runStartSolidD = 1.0F;
        float runStartAirD = 0.0F;

        int bestFloor = this.minY;
        int bestCeiling = this.minY;
        int bestScore = Integer.MIN_VALUE;

        int prevY = lowLimit;
        float prevD = this.fullDensity.sampleValue(sx, lowLimit, sz);
        if (prevD <= 0.0F) {
            inAir = true;
            runStartY = lowLimit;
            runStartSolidD = 1.0F;
            runStartAirD = prevD;
        }

        for (int y = lowLimit + stepY; y <= highLimit; y += stepY) {
            float d = this.fullDensity.sampleValue(sx, y, sz);
            if (!inAir && d <= 0.0F) {
                inAir = true;
                runStartY = y;
                runStartSolidD = prevD;
                runStartAirD = d;
            } else if (inAir && d > 0.0F) {
                int floor = interpolateCrossing(prevY == runStartY ? runStartY - stepY : runStartY - stepY, runStartSolidD, runStartY, runStartAirD);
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
        // Strongly favour the primary Nether ocean cavern containing seaLevel (y=32) or just above it
        if (floor <= this.seaLevel + 8 && ceiling >= this.seaLevel + 4) {
            bonus += 1000;
        } else if (floor >= this.seaLevel && floor <= this.seaLevel + 48) {
            bonus += 500;
        }
        return bonus + height;
    }

    private int interpolateCrossing(int y0, float d0, int y1, float d1) {
        float denom = d0 - d1;
        if (Math.abs(denom) < 1e-6F) {
            return (y0 + y1) >> 1;
        }
        float t = Math.clamp(d0 / denom, 0.0F, 1.0F);
        return Math.clamp(y0 + Math.round((y1 - y0) * t), this.minY, this.maxY + 1);
    }

    /**
     * Finds the first air block above solid ground by probing {@code density} directly on cell corners.
     */
    private int exactNoiseHeight(DensitySampler.Bound density, int x, int z, int quickHint) {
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

        float aboveDensity = density.sampleValue(sx, startY, sz);
        while (aboveDensity > 0.0F && startY < alignedMaxY) {
            startY = Math.min(alignedMaxY, startY + stride * 2);
            aboveDensity = density.sampleValue(sx, startY, sz);
        }
        if (aboveDensity > 0.0F) {
            return this.maxY + 1;
        }

        int prevY = startY;
        for (int y = startY - stride; y >= alignedMinY; y -= stride) {
            float d = density.sampleValue(sx, y, sz);
            if (d > 0.0F) {
                return this.refineTop(density, sx, sz, y, d, prevY, aboveDensity);
            }
            prevY = y;
            aboveDensity = d;
        }
        if (prevY > alignedMinY) {
            float d = density.sampleValue(sx, alignedMinY, sz);
            if (d > 0.0F) {
                return this.refineTop(density, sx, sz, alignedMinY, d, prevY, aboveDensity);
            }
        }
        return this.minY;
    }

    /** Refines the bracket [lowY (solid, >0), highY (air, <=0)] to one noise cell, then interpolates the zero crossing */
    private int refineTop(DensitySampler.Bound density, int sx, int sz, int lowY, float lowD, int highY, float highD) {
        if (highY - lowY > this.cellY) {
            int midY = lowY + this.cellY;
            float midD = density.sampleValue(sx, midY, sz);
            if (midD > 0.0F) {
                lowY = midY;
                lowD = midD;
            } else {
                highY = midY;
                highD = midD;
            }
        }
        float span = lowD - highD;
        if (span <= 0.0F) {
            return lowY + 1;
        }
        int surface = lowY + Math.round((highY - lowY) * (lowD / span)) + 1;
        return Math.clamp(surface, this.minY, this.maxY + 1);
    }

    /**
     * Extracts the cave-free terrain spine from {@code finalDensity} (Vanilla wraps terrain and noodle caves
     * as {@code min(terrain, caves)}), falling back to {@code chunkSurfaceLevel}'s inner density if present.
     */
    private static DensityFunction extractTerrainDensity(DensityFunction finalDensity, DensityFunction surfaceLevel) {
        DensityFunction cur = unwrapSimple(finalDensity);
        for (int depth = 0; depth < 4; depth++) {
            if (cur instanceof BinaryFunction bin) {
                if (bin.type() == BinaryFunction.Type.MIN) {
                    if (isTrivial(bin.left()) && !isTrivial(bin.right())) {
                        return bin.right();
                    }
                    return bin.left();
                }
                if (bin.type() == BinaryFunction.Type.ADD) {
                    cur = unwrapSimple(isTrivial(bin.left()) && !isTrivial(bin.right()) ? bin.right() : bin.left());
                    continue;
                }
            }
            break;
        }
        DensityFunction surf = unwrapSurface(surfaceLevel);
        if (surf instanceof FindTopSurfaceFunction top) {
            return top.density();
        }
        return finalDensity;
    }

    private static DensityFunction unwrapSimple(DensityFunction fn) {
        DensityFunction current = fn;
        for (int depth = 0; depth < 8; depth++) {
            if (current instanceof CacheFunction cache) {
                current = cache.input();
            } else if (current instanceof ClampFunction clamp) {
                current = clamp.input();
            } else if (current instanceof InterpolatedFunction interp) {
                current = interp.input();
            } else {
                break;
            }
        }
        return current;
    }

    private static DensityFunction unwrapSurface(DensityFunction fn) {
        DensityFunction current = fn;
        for (int depth = 0; depth < 8; depth++) {
            if (current instanceof InterpolatedFunction interp) {
                current = interp.input();
            } else if (current instanceof CacheFunction cache) {
                current = cache.input();
            } else {
                break;
            }
        }
        return current;
    }

    private static boolean containsEndIsland(DensityFunction fn, int depth) {
        if (depth > 8 || fn == null) {
            return false;
        }
        if (fn instanceof EndIslandFunction) {
            return true;
        }
        if (fn instanceof CacheFunction c) {
            return containsEndIsland(c.input(), depth + 1);
        }
        if (fn instanceof InterpolatedFunction i) {
            return containsEndIsland(i.input(), depth + 1);
        }
        if (fn instanceof ClampFunction cl) {
            return containsEndIsland(cl.input(), depth + 1);
        }
        if (fn instanceof UnaryFunction u) {
            return containsEndIsland(u.input(), depth + 1);
        }
        if (fn instanceof BinaryFunction b) {
            return containsEndIsland(b.left(), depth + 1) || containsEndIsland(b.right(), depth + 1);
        }
        return false;
    }

    private static boolean isTrivial(DensityFunction fn) {
        return fn instanceof ConstantFunction;
    }

    /** Finds the noise cell size (xz, y) from the outermost InterpolatedFunction in finalDensity */
    private static int[] detectCellSize(DensityFunction fn) {
        int[] found = findInterpolated(fn, 0);
        return found != null ? found : new int[] {4, 8};
    }

    private static int @Nullable [] findInterpolated(DensityFunction fn, int depth) {
        if (depth > 8 || fn == null) {
            return null;
        }
        if (fn instanceof InterpolatedFunction interp) {
            return new int[] {Math.max(1, interp.cellSizeXz()), Math.max(1, interp.cellSizeY())};
        }
        if (fn instanceof CacheFunction cache) {
            return findInterpolated(cache.input(), depth + 1);
        }
        if (fn instanceof ClampFunction clamp) {
            return findInterpolated(clamp.input(), depth + 1);
        }
        if (fn instanceof UnaryFunction unary) {
            return findInterpolated(unary.input(), depth + 1);
        }
        if (fn instanceof BinaryFunction binary) {
            int[] left = findInterpolated(binary.left(), depth + 1);
            return left != null ? left : findInterpolated(binary.right(), depth + 1);
        }
        return null;
    }

    /**
     * Tracks how closely the fast 2D surface estimate matches the real 3D noise surface in one dimension, shared by
     * all worker threads. Once enough samples agree, the 2D estimate is used directly at steps at least as coarse as
     * its standard deviation; for generators that diverge more (e.g. Tectonic), exact cell-aligned 3D probing stays
     * active while still benefiting from the learned upper margin.
     */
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
