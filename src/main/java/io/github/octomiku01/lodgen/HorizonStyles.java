package io.github.octomiku01.lodgen;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.feature.AbstractHugeMushroomFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.HugeFungusFeature;
import net.minecraft.world.level.levelgen.feature.RandomBooleanSelectorFeature;
import net.minecraft.world.level.levelgen.feature.RandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.SimpleRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.WeightedRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.foliageplacers.AcaciaFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.CherryFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.DarkOakFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.MegaJungleFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.MegaPineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.PineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.RandomSpreadFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer;
import net.minecraft.world.level.levelgen.material.condition.AbovePreliminarySurfaceCondition;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.HoleCondition;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NoiseThresholdCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.condition.TemperatureCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.WaterCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BandlandsRule;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.placement.CountOnEveryLayerPlacement;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement;
import net.minecraft.world.level.levelgen.placement.NoiseThresholdCountPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.jetbrains.annotations.Nullable;

/**
 * Analyses a dimension's world generator once at startup to build a compact per-biome visual profile (surface blocks
 * across elevation/underwater/snow states + dominant tree/fungus blocks, shape and density).
 * <p>
 * Runs strictly on the server using the dimension's real {@link MaterialRule} and {@link Biome} generation settings,
 * so modded biomes and custom dimensions (Terralith, Tectonic, Biomes O' Plenty, The Aether, etc.) render accurately
 * in the fast coarse horizon without per-column overhead or leaking the world seed. The resulting table (~2-3 KiB per
 * dimension) is synced once to clients via {@link HorizonStylesPayload}.
 */
public final class HorizonStyles {
    public static final byte MODE_NORMAL = 0;
    public static final byte MODE_FLOATING = 1;
    public static final byte MODE_CEILING = 2;

    public static final byte TREE_NONE = 0;
    public static final byte TREE_BLOB = 1;
    public static final byte TREE_CONE = 2;
    public static final byte TREE_TALL = 3;
    public static final byte TREE_FLAT = 4;
    public static final byte TREE_BROAD = 5;
    public static final byte TREE_FUNGUS = 6;

    public static final int FLAG_BADLANDS = 1;
    public static final int FLAG_SNOWY = 2;
    public static final int FLAG_FROZEN_WATER = 4;

    public static final int NO_HIGH_BAND = Integer.MAX_VALUE;

    /** Tree densities below this stand for less than one tree per chunk */
    public static final int SPARSE_DENSITY = 90;
    /** Average thickness of the surface layer in Minecraft's surface rules */
    private static final int SURFACE_DEPTH = 3;

    private static final Map<ResourceKey<Level>, DimensionStyles> SERVER_CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, DimensionStyles> CLIENT_CACHE = new ConcurrentHashMap<>();

    private HorizonStyles() {
    }

    public record BiomeStyle(
            BlockState topBlock,
            BlockState highTopBlock,
            int highElevationY,
            BlockState fillerBlock,
            BlockState underwaterBlock,
            BlockState deepBlock,
            BlockState trunkBlock,
            BlockState leavesBlock,
            byte treeShape,
            int treeDensity,
            int treeHeight,
            byte flags) {
        public boolean badlands() {
            return (this.flags & FLAG_BADLANDS) != 0;
        }

        public boolean snowy() {
            return (this.flags & FLAG_SNOWY) != 0;
        }

        public boolean frozenWater() {
            return (this.flags & FLAG_FROZEN_WATER) != 0;
        }
    }

    public record DimensionStyles(
            ResourceKey<Level> dimension,
            byte mode,
            BlockState defaultBlock,
            BlockState defaultFluid,
            int seaLevel,
            Map<Holder<Biome>, BiomeStyle> biomes) {
        public @Nullable BiomeStyle styleFor(Holder<Biome> biome) {
            return this.biomes.get(biome);
        }
    }

    /** Server-side cached analysis for a dimension */
    public static DimensionStyles of(ServerLevel level) {
        return SERVER_CACHE.computeIfAbsent(level.dimension(), k -> analyze(level));
    }

    public static void clearServer() {
        SERVER_CACHE.clear();
    }

    /** Client-side styles received from the server (null if none received yet) */
    public static void putClient(DimensionStyles styles) {
        CLIENT_CACHE.put(styles.dimension(), styles);
    }

    public static @Nullable DimensionStyles clientOf(ResourceKey<Level> dimension) {
        return CLIENT_CACHE.get(dimension);
    }

    public static void clearClient() {
        CLIENT_CACHE.clear();
    }

    public static byte detectMode(ServerLevel level) {
        if (level.dimensionType().hasCeiling()) {
            return MODE_CEILING;
        }
        int sea = level.getSeaLevel();
        int minY = level.getMinY();
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        if (generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            sea = settings.seaLevel();
            minY = settings.noiseSettings().clampToHeightAccessor(level).minY();
        }
        if (level.dimension().equals(Level.END) || sea <= minY) {
            return MODE_FLOATING;
        }
        return MODE_NORMAL;
    }

    private static DimensionStyles analyze(ServerLevel level) {
        long t0 = System.nanoTime();
        byte mode = detectMode(level);
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        BlockState defaultBlock = mode == MODE_FLOATING ? Blocks.END_STONE.defaultBlockState()
                : mode == MODE_CEILING ? Blocks.NETHERRACK.defaultBlockState()
                : Blocks.STONE.defaultBlockState();
        BlockState defaultFluid = mode == MODE_CEILING ? Blocks.LAVA.defaultBlockState()
                : mode == MODE_FLOATING ? Blocks.AIR.defaultBlockState()
                : Blocks.WATER.defaultBlockState();
        int seaLevel = level.getSeaLevel();
        int minY = level.getMinY();
        int maxY = level.getMaxY();
        @Nullable MaterialRule materialRule = null;
        @Nullable SurfaceContext surface = null;

        if (generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(level);
            defaultBlock = settings.defaultBlock();
            defaultFluid = settings.defaultFluid();
            seaLevel = settings.seaLevel();
            minY = ns.minY();
            maxY = ns.minY() + ns.height() - 1;
            materialRule = settings.materialRule().value();
            surface = new SurfaceContext(new WorldGenerationContext(generator, level), level.registryAccess().lookupOrThrow(Registries.NOISE));
        }

        RegistryAccess registries = level.registryAccess();
        RegistryOps<JsonElement> jsonOps = registries.createSerializationContext(JsonOps.INSTANCE);
        Registry<Biome> biomeRegistry = registries.lookupOrThrow(Registries.BIOME);
        RandomSource random = RandomSource.create(0x5EED10D0L);

        Map<Holder<Biome>, BiomeStyle> map = new HashMap<>();
        boolean loggedFailure = false;
        for (Holder.Reference<Biome> holder : biomeRegistry.listElements().toList()) {
            try {
                BiomeStyle style = analyzeBiome(holder, mode, defaultBlock, seaLevel, minY, maxY, materialRule, surface, jsonOps, random);
                map.put(holder, style);
            } catch (RuntimeException e) {
                if (!loggedFailure) {
                    loggedFailure = true;
                    LodGen.LOGGER.warn("Fallback horizon style for biome {} in {}: {}",
                            holder.key().identifier(), level.dimension().identifier(), e.toString());
                }
                map.put(holder, fallbackStyle(holder, mode, defaultBlock, seaLevel));
            }
        }

        double ms = (System.nanoTime() - t0) / 1e6;
        LodGen.LOGGER.info("Horizon styles for {} (mode={}, {} biomes) analysed in {} ms",
                level.dimension().identifier(), modeName(mode), map.size(), String.format(Locale.ROOT, "%.1f", ms));
        return new DimensionStyles(level.dimension(), mode, defaultBlock, defaultFluid, seaLevel, Map.copyOf(map));
    }

    private static String modeName(byte mode) {
        return switch (mode) {
            case MODE_FLOATING -> "floating";
            case MODE_CEILING -> "ceiling";
            default -> "normal";
        };
    }

    private static BiomeStyle analyzeBiome(
            Holder<Biome> biome,
            byte mode,
            BlockState defaultBlock,
            int seaLevel,
            int minY,
            int maxY,
            @Nullable MaterialRule rule,
            @Nullable SurfaceContext surface,
            RegistryOps<JsonElement> jsonOps,
            RandomSource random) {
        int normalY = mode == MODE_CEILING ? Math.min(maxY - 8, Math.max(minY + 16, seaLevel + 6))
                : mode == MODE_FLOATING ? Math.min(maxY - 16, Math.max(minY + 48, 64))
                : Math.min(maxY - 16, Math.max(minY + 16, seaLevel + 8));
        boolean isBadlandsBiome = biome.is(BiomeTags.IS_BADLANDS);
        int midHighY = isBadlandsBiome
                ? Math.min(maxY - 8, Math.max(normalY + 6, seaLevel + 12))
                : Math.min(maxY - 8, normalY + 44);
        int highY = Math.min(maxY - 8, normalY + 88);
        // Rules treat the ground just below the water differently from the sea floor
        boolean ocean = biome.is(BiomeTags.IS_OCEAN) || biome.is(BiomeTags.IS_DEEP_OCEAN);
        int underwaterY = Math.max(minY + 8, seaLevel - (ocean ? 24 : 8));

        boolean snowy = mode == MODE_NORMAL && biome.value().coldEnoughToSnow(new BlockPos(0, Math.max(normalY, seaLevel), 0), seaLevel);
        boolean highSnowy = mode == MODE_NORMAL && biome.value().coldEnoughToSnow(new BlockPos(0, highY, 0), seaLevel);
        boolean frozenWater = mode == MODE_NORMAL && biome.value().coldEnoughToSnow(new BlockPos(0, seaLevel, 0), seaLevel);

        EvalResult topRes = evalRule(rule, biome, normalY, 1, 32, false, snowy, seaLevel, surface, jsonOps);
        EvalResult fillerRes = evalRule(rule, biome, normalY - 2, 3, 30, false, snowy, seaLevel, surface, jsonOps);
        EvalResult midHighRes = evalRule(rule, biome, midHighY, 1, 32, false, highSnowy, seaLevel, surface, jsonOps);
        EvalResult highRes = evalRule(rule, biome, highY, 1, 32, false, highSnowy, seaLevel, surface, jsonOps);
        EvalResult waterRes = mode == MODE_NORMAL
                ? evalRule(rule, biome, underwaterY, 1, 32, true, frozenWater, seaLevel, surface, jsonOps)
                : EvalResult.NONE;

        boolean badlands = topRes.badlands || fillerRes.badlands || highRes.badlands || isBadlandsBiome;

        BlockState top = pickBlock(topRes.state, fallbackTop(biome, mode, defaultBlock, snowy));
        BlockState filler = pickBlock(fillerRes.state, fallbackFiller(biome, mode, defaultBlock, top));
        BlockState underwater = pickBlock(waterRes.state, fallbackUnderwater(biome, defaultBlock));
        BlockState deep = defaultBlock;

        // Detect an elevation band where the surface changes (e.g. badlands terracotta mesas, rocky or snowy peaks)
        BlockState highTop = top;
        int highElevationY = NO_HIGH_BAND;
        BlockState midState = pickBlock(midHighRes.state, null);
        BlockState highState = pickBlock(highRes.state, null);
        boolean highIsSnow = highState != null && (highState.is(Blocks.SNOW_BLOCK) || highState.is(Blocks.POWDER_SNOW) || highState.is(BlockTags.ICE));
        if (highIsSnow && highState != top && !isBadlandsBiome) {
            highTop = highState;
            highElevationY = midState != null && midState.equals(highState) ? midHighY : highY;
        } else if (midState != null && midState != top) {
            highTop = midState;
            highElevationY = midHighY;
        } else if (highState != null && highState != top) {
            highTop = highState;
            highElevationY = highY;
        } else if (mode == MODE_NORMAL && !snowy && highSnowy && biome.is(BiomeTags.IS_MOUNTAIN)) {
            highTop = Blocks.SNOW_BLOCK.defaultBlockState();
            highElevationY = highY;
        }

        // The rules know nothing about the snow layers that features later put on everything but ice in cold biomes
        if (snowy && !top.is(BlockTags.ICE)) {
            top = Blocks.SNOW_BLOCK.defaultBlockState();
        }

        // Analyse trees / huge fungi from the biome's real generation settings
        TreeInfo tree = analyzeTrees(biome, jsonOps, random);

        int flags = 0;
        if (badlands) {
            flags |= FLAG_BADLANDS;
        }
        if (snowy) {
            flags |= FLAG_SNOWY;
        }
        if (frozenWater) {
            flags |= FLAG_FROZEN_WATER;
        }

        return new BiomeStyle(
                top, highTop, highElevationY, filler, underwater, deep,
                tree.trunk, tree.leaves, tree.shape, tree.density, tree.height, (byte) flags);
    }

    private static BiomeStyle fallbackStyle(Holder<Biome> biome, byte mode, BlockState defaultBlock, int seaLevel) {
        boolean snowy = mode == MODE_NORMAL && biome.value().coldEnoughToSnow(new BlockPos(0, Math.max(seaLevel + 8, seaLevel), 0), seaLevel);
        boolean frozenWater = mode == MODE_NORMAL && biome.value().coldEnoughToSnow(new BlockPos(0, seaLevel, 0), seaLevel);
        BlockState top = fallbackTop(biome, mode, defaultBlock, snowy);
        BlockState filler = fallbackFiller(biome, mode, defaultBlock, top);
        BlockState underwater = fallbackUnderwater(biome, defaultBlock);
        int flags = 0;
        if (biome.is(BiomeTags.IS_BADLANDS)) {
            flags |= FLAG_BADLANDS;
        }
        if (snowy) {
            flags |= FLAG_SNOWY;
        }
        if (frozenWater) {
            flags |= FLAG_FROZEN_WATER;
        }
        return new BiomeStyle(
                top, top, NO_HIGH_BAND, filler, underwater, defaultBlock,
                Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(), TREE_NONE, 0, 0, (byte) flags);
    }

    private static BlockState pickBlock(@Nullable BlockState candidate, @Nullable BlockState fallback) {
        if (candidate != null && !candidate.isAir()) {
            return candidate;
        }
        return fallback;
    }

    private static BlockState fallbackTop(Holder<Biome> biome, byte mode, BlockState defaultBlock, boolean snowy) {
        if (mode == MODE_FLOATING) {
            return defaultBlock;
        }
        if (mode == MODE_CEILING) {
            if (biome.is(Biomes.CRIMSON_FOREST)) {
                return Blocks.CRIMSON_NYLIUM.defaultBlockState();
            }
            if (biome.is(Biomes.WARPED_FOREST)) {
                return Blocks.WARPED_NYLIUM.defaultBlockState();
            }
            if (biome.is(Biomes.SOUL_SAND_VALLEY)) {
                return Blocks.SOUL_SAND.defaultBlockState();
            }
            if (biome.is(Biomes.BASALT_DELTAS)) {
                return Blocks.BASALT.defaultBlockState();
            }
            return defaultBlock;
        }
        if (biome.is(BiomeTags.IS_BADLANDS)) {
            return Blocks.RED_SAND.defaultBlockState();
        }
        if (biome.is(Biomes.DESERT) || biome.is(BiomeTags.IS_BEACH) && !snowy) {
            return Blocks.SAND.defaultBlockState();
        }
        if (snowy) {
            return Blocks.SNOW_BLOCK.defaultBlockState();
        }
        if (biome.is(Biomes.MUSHROOM_FIELDS)) {
            return Blocks.MYCELIUM.defaultBlockState();
        }
        return Blocks.GRASS_BLOCK.defaultBlockState();
    }

    private static BlockState fallbackFiller(Holder<Biome> biome, byte mode, BlockState defaultBlock, BlockState top) {
        if (mode != MODE_NORMAL) {
            return defaultBlock;
        }
        if (top.is(Blocks.SAND)) {
            return Blocks.SANDSTONE.defaultBlockState();
        }
        if (top.is(Blocks.RED_SAND) || biome.is(BiomeTags.IS_BADLANDS)) {
            return Blocks.TERRACOTTA.defaultBlockState();
        }
        if (top.is(Blocks.GRASS_BLOCK) || top.is(Blocks.MYCELIUM) || top.is(Blocks.PODZOL) || top.is(Blocks.SNOW_BLOCK)) {
            return Blocks.DIRT.defaultBlockState();
        }
        return top;
    }

    private static BlockState fallbackUnderwater(Holder<Biome> biome, BlockState defaultBlock) {
        if (biome.is(BiomeTags.IS_DEEP_OCEAN)) {
            return Blocks.GRAVEL.defaultBlockState();
        }
        if (biome.is(Biomes.SWAMP) || biome.is(Biomes.MANGROVE_SWAMP)) {
            return Blocks.CLAY.defaultBlockState();
        }
        return biome.is(BiomeTags.IS_OCEAN) || biome.is(BiomeTags.IS_RIVER) || biome.is(BiomeTags.IS_BEACH)
                ? Blocks.SAND.defaultBlockState()
                : defaultBlock;
    }

    // ---- MaterialRule static probe evaluator ----

    private record EvalResult(@Nullable BlockState state, boolean badlands) {
        static final EvalResult NONE = new EvalResult(null, false);
        static final EvalResult BANDS = new EvalResult(Blocks.TERRACOTTA.defaultBlockState(), true);
    }

    /** What the surface rules need to know about the dimension. Noise uses a fixed seed, so the world seed stays private. */
    private static final class SurfaceContext {
        static final int PLACES = 128;
        final WorldGenerationContext world;
        final Registry<NormalNoise> noises;
        final Map<ResourceKey<NormalNoise>, double[]> noiseValues = new HashMap<>();
        final Map<MaterialRule, Map<String, List<MaterialRule>>> customRules = new IdentityHashMap<>();
        int place;
        boolean usedNoise;

        SurfaceContext(WorldGenerationContext world, Registry<NormalNoise> noises) {
            this.world = world;
            this.noises = noises;
        }

        double noise(ResourceKey<NormalNoise> key) {
            this.usedNoise = true;
            return this.noiseValues.computeIfAbsent(key, k -> {
                double[] values = new double[PLACES];
                NormalNoise parameters = this.noises.getValue(k);
                if (parameters != null) {
                    RandomSource random = RandomSource.create(k.identifier().hashCode());
                    Noise noise = parameters.create(random);
                    for (int i = 0; i < PLACES; i++) {
                        values[i] = noise.get(random.nextInt(2_000_000) - 1_000_000, 0.0, random.nextInt(2_000_000) - 1_000_000);
                    }
                }
                return values;
            })[this.place];
        }
    }

    private static EvalResult evalRule(
            @Nullable MaterialRule rule,
            Holder<Biome> biome,
            int y,
            int stoneDepthAbove,
            int stoneDepthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            @Nullable SurfaceContext surface,
            RegistryOps<JsonElement> jsonOps) {
        if (rule == null || surface == null) {
            return EvalResult.NONE;
        }
        // Noise mixes several blocks within a biome: take the one most places get, not the one at noise value 0
        Map<EvalResult, Integer> votes = new LinkedHashMap<>();
        for (int place = 0; place < SurfaceContext.PLACES; place++) {
            surface.place = place;
            surface.usedNoise = false;
            votes.merge(evalRuleDepth(rule, biome, y, stoneDepthAbove, stoneDepthBelow, underwater, cold, seaLevel, surface, jsonOps, 0), 1, Integer::sum);
            if (!surface.usedNoise) {
                break; // Same result everywhere
            }
        }
        return Collections.max(votes.entrySet(), Map.Entry.comparingByValue()).getKey();
    }

    private static EvalResult evalRuleDepth(
            MaterialRule rule,
            Holder<Biome> biome,
            int y,
            int depthAbove,
            int depthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            @Nullable SurfaceContext surface,
            RegistryOps<JsonElement> jsonOps,
            int depth) {
        if (depth > 32) {
            return EvalResult.NONE;
        }
        if (rule instanceof MaterialRule.HolderHolder ref) {
            return evalRuleDepth(ref.holder().value(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, jsonOps, depth + 1);
        }
        if (rule instanceof BlockRule blockRule) {
            return new EvalResult(blockRule.resultState(), false);
        }
        if (rule instanceof BandlandsRule) {
            return EvalResult.BANDS;
        }
        if (rule instanceof SequenceRule seq) {
            for (MaterialRule child : seq.sequence()) {
                EvalResult res = evalRuleDepth(child, biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, jsonOps, depth + 1);
                if (res.state != null || res.badlands) {
                    return res;
                }
            }
            return EvalResult.NONE;
        }
        if (rule instanceof ConditionRule cond) {
            if (evalCondition(cond.ifTrue(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, 0)) {
                return evalRuleDepth(cond.thenRun(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, jsonOps, depth + 1);
            }
            return EvalResult.NONE;
        }
        // Modded composite rules (e.g. TerraBlender merged surface rules): inspect via JSON codec
        return evalCustomRuleViaJson(rule, biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, jsonOps, depth);
    }

    private static boolean evalCondition(
            MaterialCondition condition,
            Holder<Biome> biome,
            int y,
            int depthAbove,
            int depthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            @Nullable SurfaceContext surface,
            int depth) {
        if (depth > 16) {
            return false;
        }
        if (condition instanceof MaterialCondition.HolderHolder ref) {
            return evalCondition(ref.holder().value(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
        }
        if (condition instanceof BiomeCondition bc) {
            return bc.biomes().contains(biome);
        }
        if (condition instanceof NotCondition not) {
            return !evalCondition(not.target(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
        }
        if (condition instanceof AbovePreliminarySurfaceCondition) {
            return true;
        }
        if (condition instanceof HoleCondition || condition instanceof SteepCondition) {
            return false;
        }
        if (condition instanceof TemperatureCondition) {
            return cold;
        }
        if (condition instanceof StoneDepthCondition sd) {
            int stoneDepth = sd.surfaceType() == CaveSurface.CEILING ? depthBelow : depthAbove;
            int surfaceDepth = sd.addSurfaceDepth() ? SURFACE_DEPTH : 0;
            int secondary = sd.secondaryDepthRange() > 0 ? sd.secondaryDepthRange() / 2 : 0;
            return stoneDepth <= 1 + sd.offset() + surfaceDepth + secondary;
        }
        if (condition instanceof WaterCondition wc) {
            return !underwater
                    || y + (wc.addStoneDepth() ? depthAbove : 0) >= seaLevel + wc.offset() + wc.surfaceDepthMultiplier() * SURFACE_DEPTH;
        }
        if (condition instanceof YCondition yc) {
            int anchorY = surface != null ? yc.anchor().resolveY(surface.world) : 0;
            return y + (yc.addStoneDepth() ? depthAbove : 0) >= anchorY + yc.surfaceDepthMultiplier() * SURFACE_DEPTH;
        }
        if (condition instanceof VerticalGradientCondition vg) {
            if (surface == null) {
                return false;
            }
            int trueY = vg.trueAtAndBelow().resolveY(surface.world);
            int falseY = vg.falseAtAndAbove().resolveY(surface.world);
            if (y <= trueY) {
                return true;
            }
            if (y >= falseY) {
                return false;
            }
            return y <= (trueY + falseY) / 2;
        }
        if (condition instanceof NoiseThresholdCondition nt) {
            double value = surface != null ? surface.noise(nt.noise()) : 0.0;
            return value >= nt.minThreshold() && value <= nt.maxThreshold();
        }
        return false;
    }

    /** Handles modded composite MaterialRules (such as TerraBlender's merged rule) cleanly through their codec JSON */
    private static EvalResult evalCustomRuleViaJson(
            MaterialRule rule,
            Holder<Biome> biome,
            int y,
            int depthAbove,
            int depthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            @Nullable SurfaceContext surface,
            RegistryOps<JsonElement> jsonOps,
            int depth) {
        String ns = biome.unwrapKey().map(k -> k.identifier().getNamespace()).orElse("minecraft");
        List<MaterialRule> parts = surface == null
                ? customRuleParts(rule, ns, jsonOps)
                : surface.customRules.computeIfAbsent(rule, r -> new HashMap<>()).computeIfAbsent(ns, n -> customRuleParts(rule, n, jsonOps));
        for (MaterialRule part : parts) {
            EvalResult res = evalRuleDepth(part, biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, jsonOps, depth + 1);
            if (res.state != null || res.badlands) {
                return res;
            }
        }
        return EvalResult.NONE;
    }

    /** Rules inside a modded composite rule that apply to biomes of the given namespace, in order */
    private static List<MaterialRule> customRuleParts(MaterialRule rule, String ns, RegistryOps<JsonElement> jsonOps) {
        List<MaterialRule> parts = new ArrayList<>();
        try {
            JsonElement encoded = MaterialRule.DIRECT_CODEC.encodeStart(jsonOps, rule).result().orElse(null);
            if (encoded != null && encoded.isJsonObject()) {
                JsonObject obj = encoded.getAsJsonObject();
                if (obj.has("sources") && obj.get("sources").isJsonObject() && obj.getAsJsonObject("sources").has(ns)) {
                    MaterialRule.DIRECT_CODEC.parse(jsonOps, obj.getAsJsonObject("sources").get(ns)).result().ifPresent(parts::add);
                }
                if (obj.has("base")) {
                    MaterialRule.DIRECT_CODEC.parse(jsonOps, obj.get("base")).result().ifPresent(parts::add);
                }
            }
        } catch (RuntimeException ignored) {
            // Custom rule couldn't be encoded cleanly: fall back to defaults
        }
        return parts;
    }

    // ---- Tree & Fungus analyzer ----

    private record TreeInfo(BlockState trunk, BlockState leaves, byte shape, int density, int height) {
        static final TreeInfo NONE = new TreeInfo(Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(), TREE_NONE, 0, 0);
    }

    private record TreeCandidate(BlockState trunk, BlockState leaves, byte shape, double expectedPerChunk, int height, int radius) {
    }

    private static TreeInfo analyzeTrees(Holder<Biome> biome, RegistryOps<JsonElement> jsonOps, RandomSource random) {
        List<HolderSet<PlacedFeature>> steps = biome.value().getGenerationSettings().features();
        List<TreeCandidate> found = new ArrayList<>();
        for (HolderSet<PlacedFeature> step : steps) {
            for (Holder<PlacedFeature> placedHolder : step) {
                try {
                    if (placedHolder == null || !placedHolder.isBound()) {
                        continue;
                    }
                    PlacedFeature placed = placedHolder.value();
                    double count = estimatePlacementCount(placed.placement(), random);
                    if (count <= 0.001) {
                        continue;
                    }
                    if (placed.feature() != null && placed.feature().isBound()) {
                        collectTrees(placed.feature().value(), count, found, jsonOps, random, 0);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        if (found.isEmpty()) {
            return TreeInfo.NONE;
        }

        double totalCount = 0.0;
        for (TreeCandidate c : found) {
            totalCount += c.expectedPerChunk;
        }
        // Pick the trees that shape the view from afar: number times height, so that many bushes don't beat fewer big
        // trees; prefer real trees over mushrooms if comparable
        TreeCandidate best = found.stream()
                .max(Comparator.comparingDouble(c -> c.expectedPerChunk * c.height * (c.shape == TREE_FUNGUS ? 0.65 : 1.0)))
                .orElse(found.getFirst());

        if (totalCount < 0.01) {
            return TreeInfo.NONE;
        }
        int density = treeDensity(totalCount, best);
        return new TreeInfo(best.trunk, best.leaves, best.shape, density, Math.clamp(best.height, 3, 24));
    }

    /**
     * Density for {@code VoxyCoarseSink.hasTree}: below {@link #SPARSE_DENSITY} it is trees per chunk, above it a chance
     * per 8x8 cell. In real terrain a tree attempt covers about 8 % of a chunk with leaves, whatever the biome, so wide
     * crowns need fewer trees.
     */
    private static int treeDensity(double attemptsPerChunk, TreeCandidate tree) {
        int crownArea = switch (tree.shape) {
            case TREE_FLAT, TREE_BROAD -> 81;
            case TREE_TALL -> 49;
            default -> 29;
        };
        double trees = attemptsPerChunk * 0.08 * 256 / crownArea;
        if (tree.shape == TREE_BLOB && tree.radius > 2) {
            trees *= (2 * tree.radius + 1) / 5.0; // The 8 % are for the usual radius of 2
        }
        return trees < 1.0
                ? Math.clamp(Math.round(trees * SPARSE_DENSITY), 1, SPARSE_DENSITY - 1)
                : Math.clamp(Math.round(trees * 64 + 17), SPARSE_DENSITY, 245);
    }

    private static void collectTrees(
            @Nullable Feature feature,
            double weight,
            List<TreeCandidate> out,
            RegistryOps<JsonElement> jsonOps,
            RandomSource random,
            int depth) {
        if (feature == null || depth > 6 || weight <= 0.001) {
            return;
        }
        if (feature instanceof TreeFeature tree) {
            BlockState trunk = tree.trunkProvider() != null ? sampleProvider(tree.trunkProvider().value(), random) : Blocks.AIR.defaultBlockState();
            BlockState leaves = tree.foliageProvider() != null ? sampleProvider(tree.foliageProvider().value(), random) : Blocks.AIR.defaultBlockState();
            if (!leaves.isAir()) {
                if (trunk.isAir()) {
                    trunk = Blocks.OAK_LOG.defaultBlockState();
                }
                int baseHeight = tree.trunkPlacer() != null ? tree.trunkPlacer().getBaseHeight() : 5;
                byte shape = classifyFoliage(tree.foliagePlacer(), baseHeight);
                int radius = tree.foliagePlacer() != null ? tree.foliagePlacer().foliageRadius(random, baseHeight) : 2;
                out.add(new TreeCandidate(trunk, leaves, shape, weight, Math.max(1, baseHeight), radius));
            }
            return;
        }
        if (feature instanceof HugeFungusFeature fungus) {
            BlockState stem = fungus.stemState() != null ? fungus.stemState() : Blocks.AIR.defaultBlockState();
            BlockState hat = fungus.hatState() != null ? fungus.hatState() : Blocks.AIR.defaultBlockState();
            if (!hat.isAir()) {
                out.add(new TreeCandidate(stem.isAir() ? hat : stem, hat, TREE_FUNGUS, weight, 6, 2));
            }
            return;
        }
        if (feature instanceof AbstractHugeMushroomFeature mushroom) {
            BlockState stem = mushroom.stemProvider() != null ? sampleProvider(mushroom.stemProvider().value(), random) : Blocks.AIR.defaultBlockState();
            BlockState cap = mushroom.capProvider() != null ? sampleProvider(mushroom.capProvider().value(), random) : Blocks.AIR.defaultBlockState();
            if (!cap.isAir()) {
                out.add(new TreeCandidate(stem.isAir() ? cap : stem, cap, TREE_FUNGUS, weight, 5, 2));
            }
            return;
        }
        if (feature instanceof RandomSelectorFeature sel) {
            double remaining = 1.0; // Minecraft tries one after the other: each chance only counts if none before it hit
            for (WeightedPlacedFeature wf : sel.features()) {
                double p = Math.clamp(wf.chance(), 0.0f, 1.0f);
                collectTrees(wf.feature().value().feature().value(), weight * remaining * p, out, jsonOps, random, depth + 1);
                remaining *= 1.0 - p;
            }
            if (remaining > 0.01) {
                collectTrees(sel.defaultFeature().value().feature().value(), weight * remaining, out, jsonOps, random, depth + 1);
            }
            return;
        }
        if (feature instanceof SimpleRandomSelectorFeature sel) {
            int n = sel.features().size();
            if (n > 0) {
                double share = weight / n;
                for (Holder<PlacedFeature> pf : sel.features()) {
                    collectTrees(pf.value().feature().value(), share, out, jsonOps, random, depth + 1);
                }
            }
            return;
        }
        if (feature instanceof WeightedRandomSelectorFeature sel) {
            var list = sel.features().unwrap();
            int total = 0;
            for (var entry : list) {
                total += entry.weight();
            }
            if (total > 0) {
                for (var entry : list) {
                    collectTrees(entry.value().value().feature().value(), weight * entry.weight() / total, out, jsonOps, random, depth + 1);
                }
            }
            return;
        }
        if (feature instanceof RandomBooleanSelectorFeature sel) {
            collectTrees(sel.featureTrue().value().feature().value(), weight * 0.5, out, jsonOps, random, depth + 1);
            collectTrees(sel.featureFalse().value().feature().value(), weight * 0.5, out, jsonOps, random, depth + 1);
            return;
        }
        // Fallback for custom modded tree features: inspect encoded JSON for LOGS & LEAVES blocks
        inspectModdedTreeJson(feature, weight, out, jsonOps);
    }

    private static void inspectModdedTreeJson(Feature feature, double weight, List<TreeCandidate> out, RegistryOps<JsonElement> jsonOps) {
        String className = feature.getClass().getName();
        if (className.startsWith("net.minecraft.")) {
            return;
        }
        try {
            JsonElement json = Feature.DIRECT_CODEC.encodeStart(jsonOps, feature).result().orElse(null);
            if (json == null) {
                return;
            }
            BlockState[] found = new BlockState[2]; // [0] = log, [1] = leaves
            scanJsonForTreeBlocks(json, found, 0);
            if (found[0] != null && found[1] != null) {
                out.add(new TreeCandidate(found[0], found[1], TREE_BLOB, weight, 5, 2));
            }
        } catch (RuntimeException ignored) {
            // Skip non-encodable modded features safely
        }
    }

    private static void scanJsonForTreeBlocks(JsonElement elem, BlockState[] found, int depth) {
        if (depth > 8 || (found[0] != null && found[1] != null)) {
            return;
        }
        if (elem.isJsonObject()) {
            JsonObject obj = elem.getAsJsonObject();
            if (obj.has("Name") && obj.get("Name").isJsonPrimitive()) {
                Identifier id = Identifier.tryParse(obj.get("Name").getAsString());
                if (id != null) {
                    BuiltInRegistries.BLOCK.getOptional(id).ifPresent(block -> {
                        BlockState state = block.defaultBlockState();
                        if (found[0] == null && state.is(BlockTags.LOGS)) {
                            found[0] = state;
                        } else if (found[1] == null && (state.is(BlockTags.LEAVES) || state.is(BlockTags.WART_BLOCKS))) {
                            found[1] = state;
                        }
                    });
                }
            }
            for (var entry : obj.entrySet()) {
                scanJsonForTreeBlocks(entry.getValue(), found, depth + 1);
            }
        } else if (elem.isJsonArray()) {
            for (JsonElement child : elem.getAsJsonArray()) {
                scanJsonForTreeBlocks(child, found, depth + 1);
            }
        }
    }

    private static BlockState sampleProvider(@Nullable net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider provider, RandomSource random) {
        if (provider == null) {
            return Blocks.AIR.defaultBlockState();
        }
        try {
            BlockState state = provider.getState(null, random, BlockPos.ZERO);
            return state != null ? state : Blocks.AIR.defaultBlockState();
        } catch (RuntimeException e) {
            return Blocks.AIR.defaultBlockState();
        }
    }

    private static byte classifyFoliage(@Nullable FoliagePlacer placer, int baseHeight) {
        if (placer instanceof SpruceFoliagePlacer || placer instanceof PineFoliagePlacer || placer instanceof MegaPineFoliagePlacer) {
            return TREE_CONE;
        }
        if (placer instanceof MegaJungleFoliagePlacer || baseHeight >= 10) {
            return TREE_TALL;
        }
        if (placer instanceof AcaciaFoliagePlacer) {
            return TREE_FLAT;
        }
        if (placer instanceof DarkOakFoliagePlacer || placer instanceof CherryFoliagePlacer || placer instanceof RandomSpreadFoliagePlacer) {
            return TREE_BROAD;
        }
        return TREE_BLOB;
    }

    private static double estimatePlacementCount(List<PlacementModifier> modifiers, RandomSource random) {
        double count = 1.0;
        for (PlacementModifier mod : modifiers) {
            if (mod instanceof CountPlacement cp) {
                count *= averageIntProvider(cp.count(), random);
            } else if (mod instanceof CountOnEveryLayerPlacement cl) {
                count *= averageIntProvider(cl.count(), random);
            } else if (mod instanceof net.minecraft.world.level.levelgen.placement.RarityFilter rf) {
                if (rf.chance() > 0) {
                    count /= rf.chance();
                }
            } else if (mod instanceof NoiseBasedCountPlacement nc) {
                double est = Math.max(0.0, nc.noiseToCountRatio() * (0.35 + nc.noiseOffset()));
                count *= Math.max(0.25, est);
            } else if (mod instanceof NoiseThresholdCountPlacement nt) {
                count *= 0.5 * (nt.belowNoise() + nt.aboveNoise());
            }
        }
        return count;
    }

    private static double averageIntProvider(IntProvider provider, RandomSource random) {
        if (provider.minInclusive() == provider.maxInclusive()) {
            return provider.minInclusive();
        }
        int samples = 1024; // Rare trees are often a 5 % chance of one
        double sum = 0.0;
        for (int i = 0; i < samples; i++) {
            sum += provider.sample(random);
        }
        return sum / samples;
    }

    /** Utility for serializing/deserializing BlockStates compactly via Vanilla's synced state ID table */
    static int stateId(BlockState state) {
        return Block.getId(state);
    }

    static BlockState stateFromId(int id) {
        BlockState state = Block.stateById(id);
        return state != null ? state : Blocks.AIR.defaultBlockState();
    }
}
