package io.github.octomiku01.lodgen;

import java.util.Locale;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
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
 * Samples ground height and biome directly from the world generator's noise without running chunk generation.
 * <p>
 * For {@link NoiseBasedChunkGenerator}, uses two fast paths:
 * <ol>
 * <li>When the router's 2D {@code preliminarySurfaceLevel} tracks the real surface closely enough for the requested
 *     step, a single 2D density evaluation yields the height.</li>
 * <li>Otherwise (calibration, fine steps, End islands, or generators like Tectonic whose 3D terrain diverges from the
 *     preliminary surface), probes {@code finalDensity} directly on noise-cell corners with linear zero-crossing
 *     interpolation—skipping {@code NoiseChunk}, {@code Aquifer}, and per-block vertical scans.</li>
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
    private final BiomeSource biomes;
    /** Height of the ground at sampled block positions; shared by all threads in the dimension */
    private final ChunkCache<Integer> heights;
    private final Estimate estimate;
    private final int minY;
    private final int maxY;
    private final int cellXz;
    private final int cellY;
    private final @Nullable DensityFunction quickSurface;
    private final @Nullable DensityFunction finalDensity;

    LodHorizonSampler(ServerLevel level, ChunkCache<Integer> heights, Estimate estimate) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        this.randomState = level.getChunkSource().randomState();
        this.biomes = this.generator.getBiomeSource();
        this.heights = heights;
        this.estimate = estimate;
        if (this.generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            NoiseSettings noiseSettings = settings.noiseSettings().clampToHeightAccessor(level);
            this.minY = noiseSettings.minY();
            this.maxY = noiseSettings.minY() + noiseSettings.height() - 1;
            this.cellXz = Math.max(1, noiseSettings.getCellWidth());
            this.cellY = Math.max(1, noiseSettings.getCellHeight());
            this.finalDensity = this.randomState.router().finalDensity();
            DensityFunction surfaceFn = this.randomState.router().preliminarySurfaceLevel();
            // End/Nether use constant 0 for preliminarySurfaceLevel
            this.quickSurface = surfaceFn == DensityFunctions.zero() || surfaceFn.minValue() == surfaceFn.maxValue() ? null : surfaceFn;
        } else {
            this.minY = level.getMinY();
            this.maxY = level.getMaxY();
            this.cellXz = 4;
            this.cellY = 8;
            this.quickSurface = null;
            this.finalDensity = null;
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
                    gridBiomes[row + vx] = this.biomes.getNoiseBiome(QuartPos.fromBlock(wx), QuartPos.fromBlock(surface),
                            QuartPos.fromBlock(wz), this.randomState.sampler());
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
                gridBiomes[row + vx] = this.biomes.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(surface),
                        QuartPos.fromBlock(z), this.randomState.sampler());
            }
        }
        return new Grid(gridHeights, gridBiomes);
    }

    /** Legacy chunk corner sampling (used by {@link LodPregen} and older network clients) */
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
                chunkBiomes[i * corners + j] = this.biomes.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(surface),
                        QuartPos.fromBlock(z), this.randomState.sampler());
            }
        }
        return new HorizonSamples(step, chunkHeights, chunkBiomes);
    }

    private int height(int x, int z, int step) {
        if (this.finalDensity == null) {
            return this.generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, this.level, this.randomState);
        }
        if (this.quickSurface != null) {
            int quick = (int) Math.round(this.quickSurface.compute(new DensityFunction.SinglePointContext(x, 0, z)));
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

    private double density(int x, int y, int z) {
        return this.finalDensity.compute(new DensityFunction.SinglePointContext(x, y, z));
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

        double aboveDensity = this.density(sx, startY, sz);
        while (aboveDensity > 0.0 && startY < alignedMaxY) {
            startY = Math.min(alignedMaxY, startY + stride * 2);
            aboveDensity = this.density(sx, startY, sz);
        }
        if (aboveDensity > 0.0) {
            return this.maxY + 1;
        }

        int prevY = startY;
        for (int y = startY - stride; y >= alignedMinY; y -= stride) {
            double d = this.density(sx, y, sz);
            if (d > 0.0) {
                return this.refineSurface(sx, sz, y, d, prevY, aboveDensity);
            }
            prevY = y;
            aboveDensity = d;
        }
        if (prevY > alignedMinY) {
            double d = this.density(sx, alignedMinY, sz);
            if (d > 0.0) {
                return this.refineSurface(sx, sz, alignedMinY, d, prevY, aboveDensity);
            }
        }
        return this.minY;
    }

    private int refineSurface(int sx, int sz, int lowY, double lowD, int highY, double highD) {
        if (highY - lowY > this.cellY) {
            int midY = lowY + this.cellY;
            double midD = this.density(sx, midY, sz);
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

        int upperMargin() {
            return this.cachedMargin;
        }

        int offset(int step) {
            int finest = this.finestStep;
            return finest > 0 && step >= finest ? this.cachedOffset : UNKNOWN;
        }
    }
}
