package io.github.octomiku01.lodgen;

import java.util.Locale;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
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
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import org.jetbrains.annotations.Nullable;

/**
 * Samples ground height and biome directly from the world generator's noise without running chunk generation.
 * <p>
 * For {@link NoiseBasedChunkGenerator}, uses two fast paths:
 * <ol>
 * <li>When the router's 2D {@code chunkSurfaceLevel} tracks the real surface closely enough for the requested step,
 *     a single 2D density evaluation yields the height (~2 microseconds per column).</li>
 * <li>Otherwise (calibration, fine steps, End islands, or generators like Tectonic whose 3D terrain diverges from the
 *     preliminary surface), probes {@code finalDensity} directly on noise-cell corners with a cached
 *     {@link SamplerContext} and linear zero-crossing interpolation—skipping {@code NoiseChunk}, {@code Aquifer}, and
 *     per-block vertical scans.</li>
 * </ol>
 * One instance per worker thread; the shared {@link ChunkCache} and {@link Estimate} are thread-safe.
 */
final class LodHorizonSampler {
    /** A 32 x 32 grid of ground heights and biomes for one coarse Voxy WorldSection column */
    record Grid(int[] heights, Holder<Biome>[] biomes) {
    }

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final BiomeResolver biomes;
    /** Height of the ground at sampled block positions; shared by all threads in the dimension */
    private final ChunkCache<Integer> heights;
    private final Estimate estimate;
    private final int minY;
    private final int maxY;
    private final int cellXz;
    private final int cellY;
    private final @Nullable DensitySampler.Bound quickSurface;
    private final @Nullable DensitySampler.Bound finalDensity;

    LodHorizonSampler(ServerLevel level, ChunkCache<Integer> heights, Estimate estimate) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        this.randomState = level.getChunkSource().randomState();
        this.heights = heights;
        this.estimate = estimate;
        if (this.generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            NoiseSettings noiseSettings = settings.noiseSettings().clampToHeightAccessor(level);
            this.minY = noiseSettings.minY();
            this.maxY = noiseSettings.minY() + noiseSettings.height() - 1;
            NoiseRouter router = settings.noiseRouter();
            int[] cell = detectCellSize(router.finalDensity());
            this.cellXz = cell[0];
            this.cellY = cell[1];
            SamplerContext ctx = SamplerContext.builder().enableCaches().build();
            DensitySamplerSet samplers = this.randomState.samplersWithContext(ctx);
            this.finalDensity = samplers.get(router.finalDensity());
            // Unwrap the outer 16x1 interpolation on chunkSurfaceLevel so arbitrary grid steps evaluate one point
            DensityFunction surfaceFn = unwrapSurface(router.chunkSurfaceLevel());
            this.quickSurface = isTrivial(surfaceFn) ? null : samplers.get(surfaceFn);
            // Share the cached SamplerContext with biome lookups so 2D climate noises are reused
            this.biomes = this.generator.getBiomeSource().createResolver(this.randomState.createClimateSampler(ctx));
        } else {
            this.minY = level.getMinY();
            this.maxY = level.getMaxY();
            this.cellXz = 4;
            this.cellY = 8;
            this.quickSurface = null;
            this.finalDensity = null;
            this.biomes = this.generator.getBiomeSource().createUncachedResolver(this.randomState);
        }
    }

    /**
     * Samples a {@code size} x {@code size} grid of columns starting at {@code (originX, originZ)} with {@code step}
     * blocks between adjacent columns (e.g. {@code size = 32, step = 1 << lodLevel} for a Voxy {@code WorldSection}).
     * Index is {@code vx + vz * size}.
     */
    Grid sampleGrid(int originX, int originZ, int step, int size) {
        int count = size * size;
        int[] gridHeights = new int[count];
        Holder<Biome>[] gridBiomes = HorizonSamples.newBiomes(count);
        // When step is finer than the noise cell size (e.g. L1 = 2 blocks vs cellXz = 4), sample once per noise cell
        // corner and bilinearly interpolate between corners: ~3.5x faster and smoother slopes
        if (this.finalDensity != null && step < this.cellXz && (this.cellXz % step) == 0 && (size * step) % this.cellXz == 0) {
            int ratio = this.cellXz / step;
            int cells = (size * step) / this.cellXz;
            int corners = cells + 1;
            int[] cornerH = new int[corners * corners];
            for (int cz = 0; cz < corners; cz++) {
                int z = originZ + cz * this.cellXz;
                int row = cz * corners;
                for (int cx = 0; cx < corners; cx++) {
                    cornerH[row + cx] = this.height(originX + cx * this.cellXz, z, step);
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
                    gridBiomes[row + vx] = this.biomes.getNoiseBiome(QuartPos.fromBlock(wx), QuartPos.fromBlock(surface), QuartPos.fromBlock(wz));
                }
            }
            return new Grid(gridHeights, gridBiomes);
        }
        int half = step >> 1;
        for (int vz = 0; vz < size; vz++) {
            int z = originZ + vz * step + half;
            int row = vz * size;
            for (int vx = 0; vx < size; vx++) {
                int x = originX + vx * step + half;
                int height = this.height(x, z, step);
                int surface = Math.max(height, this.minY);
                gridHeights[row + vx] = height;
                gridBiomes[row + vx] = this.biomes.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(surface), QuartPos.fromBlock(z));
            }
        }
        return new Grid(gridHeights, gridBiomes);
    }

    /**
     * Legacy chunk corner sampling (used by {@link LodPregen} and older network clients).
     *
     * @param step blocks between the grid corners (4, 8 or 16)
     */
    HorizonSamples sample(int chunkX, int chunkZ, int step) {
        int corners = HorizonSamples.corners(step);
        int[] chunkHeights = new int[corners * corners];
        Holder<Biome>[] chunkBiomes = HorizonSamples.newBiomes(corners * corners);
        for (int i = 0; i < corners; i++) {
            for (int j = 0; j < corners; j++) {
                int x = chunkX * 16 + i * step;
                int z = chunkZ * 16 + j * step;
                int height = this.heights.get(LodGenerator.pack(x, z), key -> this.height(x, z, step));
                int surface = Math.max(height, this.minY);
                chunkHeights[i * corners + j] = height;
                chunkBiomes[i * corners + j] = this.biomes.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(surface), QuartPos.fromBlock(z));
            }
        }
        return new HorizonSamples(step, chunkHeights, chunkBiomes);
    }

    private int height(int x, int z, int step) {
        if (this.finalDensity == null) {
            return this.generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, this.level, this.randomState);
        }
        if (this.quickSurface != null) {
            int quick = Math.round(this.quickSurface.sampleValue(x, 0, z));
            if (step >= 4) {
                int offset = this.estimate.offset(step);
                if (offset != Estimate.UNKNOWN) {
                    return Math.clamp(quick + offset, this.minY, this.maxY + 1);
                }
            }
            int exact = this.exactNoiseHeight(x, z, quick);
            this.estimate.learn(exact - quick);
            return exact;
        }
        return this.exactNoiseHeight(x, z, Integer.MIN_VALUE);
    }

    /**
     * Finds the first air block above solid ground by probing {@code finalDensity} directly on cell corners.
     * Stepping at {@code 2 * cellY} and linearly interpolating the zero crossing inside the surface cell avoids
     * allocating a {@code NoiseChunk} or scanning hundreds of empty air blocks.
     */
    private int exactNoiseHeight(int x, int z, int quickHint) {
        // Align to noise cell corners so InterpolatedFunction evaluates 1 corner instead of 8
        int sx = Math.floorDiv(x, this.cellXz) * this.cellXz;
        int sz = Math.floorDiv(z, this.cellXz) * this.cellXz;
        int alignedMaxY = Math.floorDiv(this.maxY, this.cellY) * this.cellY;
        int alignedMinY = Math.floorDiv(this.minY, this.cellY) * this.cellY;
        int stride = this.cellY * 2;

        // Start just above the expected surface when we have a calibrated upper bound, falling back upward if solid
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

        float aboveDensity = this.finalDensity.sampleValue(sx, startY, sz);
        while (aboveDensity > 0.0F && startY < alignedMaxY) {
            startY = Math.min(alignedMaxY, startY + stride * 2);
            aboveDensity = this.finalDensity.sampleValue(sx, startY, sz);
        }
        if (aboveDensity > 0.0F) {
            return this.maxY + 1;
        }

        int prevY = startY;
        for (int y = startY - stride; y >= alignedMinY; y -= stride) {
            float d = this.finalDensity.sampleValue(sx, y, sz);
            if (d > 0.0F) {
                return this.refineSurface(sx, sz, y, d, prevY, aboveDensity);
            }
            prevY = y;
            aboveDensity = d;
        }
        if (prevY > alignedMinY) {
            float d = this.finalDensity.sampleValue(sx, alignedMinY, sz);
            if (d > 0.0F) {
                return this.refineSurface(sx, sz, alignedMinY, d, prevY, aboveDensity);
            }
        }
        return this.minY;
    }

    /** Refines the bracket [lowY (solid, >0), highY (air, <=0)] to one noise cell, then interpolates the zero crossing */
    private int refineSurface(int sx, int sz, int lowY, float lowD, int highY, float highD) {
        if (highY - lowY > this.cellY) {
            int midY = lowY + this.cellY;
            float midD = this.finalDensity.sampleValue(sx, midY, sz);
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
        // Linear interpolation matches Vanilla's vertical cell interpolation along cell corners
        int surface = lowY + Math.round((highY - lowY) * (lowD / span)) + 1;
        return Math.clamp(surface, this.minY, this.maxY + 1);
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
                    double mean = this.sum / this.count;
                    double spread = Math.sqrt(Math.max(0.0, this.sumSquares / this.count - mean * mean));
                    int finest = 0;
                    for (int candidate = COARSEST_STEP; candidate >= 4 && spread <= Math.max(candidate, 6); candidate /= 2) {
                        finest = candidate;
                    }
                    this.cachedOffset = (int) Math.round(mean);
                    this.cachedMargin = Math.max(32, this.maxPositive + 32);
                    if (this.count >= FREEZE_AT) {
                        this.frozen = true;
                        this.finestStep = finest;
                        LodGen.LOGGER.info("Horizon: 2D surface estimate calibrated (offset {} blocks, spread {} blocks over {} samples): {}",
                                String.format(Locale.ROOT, "%.1f", mean), String.format(Locale.ROOT, "%.1f", spread), this.count,
                                finest == 0 ? "using fast 3D noise probing"
                                        : "used directly at step " + finest + "+ blocks");
                    } else if (this.finestStep == -1) {
                        this.finestStep = finest;
                    }
                }
            }
        }

        /** Safe margin above the 2D surface estimate to begin downward 3D probing, or UNKNOWN before calibration */
        int upperMargin() {
            return this.cachedMargin;
        }

        /** @return offset to add to the 2D surface estimate at this step, or UNKNOWN if exact 3D probing is needed */
        int offset(int step) {
            int finest = this.finestStep;
            return finest > 0 && step >= finest ? this.cachedOffset : UNKNOWN;
        }
    }
}
