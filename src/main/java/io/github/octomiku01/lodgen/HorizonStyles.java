package io.github.octomiku01.lodgen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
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
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.util.valueproviders.IntProviders;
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
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.HugeFungusConfiguration;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.HugeMushroomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomBooleanFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.foliageplacers.AcaciaFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.CherryFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.DarkOakFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.MegaJungleFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.MegaPineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.PineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.RandomSpreadFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.jetbrains.annotations.Nullable;

/**
 * Analyses a dimension's world generator once at startup to build a compact per-biome visual profile (surface blocks
 * across elevation/underwater/snow states + dominant tree/fungus blocks, shape and density).
 * <p>
 * Runs strictly on the server using the dimension's real {@link SurfaceRules.RuleSource} and {@link Biome} generation
 * settings, so modded biomes and custom dimensions (Terralith, Tectonic, Biomes O' Plenty, The Aether, etc.) render
 * accurately in the fast coarse horizon without per-column overhead or leaking the world seed.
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

    public static DimensionStyles of(ServerLevel level) {
        return SERVER_CACHE.computeIfAbsent(level.dimension(), k -> analyze(level));
    }

    public static void clearServer() {
        SERVER_CACHE.clear();
    }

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

        RegistryAccess registries = level.registryAccess();
        RegistryOps<JsonElement> jsonOps = registries.createSerializationContext(JsonOps.INSTANCE);
        @Nullable JsonObject surfaceRuleJson = null;

        if (generator instanceof NoiseBasedChunkGenerator noiseGen) {
            NoiseGeneratorSettings settings = noiseGen.generatorSettings().value();
            NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(level);
            defaultBlock = settings.defaultBlock();
            defaultFluid = settings.defaultFluid();
            seaLevel = settings.seaLevel();
            minY = ns.minY();
            maxY = ns.minY() + ns.height() - 1;
            try {
                JsonElement encoded = SurfaceRules.RuleSource.CODEC.encodeStart(jsonOps, settings.surfaceRule()).result().orElse(null);
                if (encoded != null && encoded.isJsonObject()) {
                    surfaceRuleJson = encoded.getAsJsonObject();
                }
            } catch (RuntimeException e) {
                LodGen.LOGGER.debug("Could not serialize surface rules for {}: {}", level.dimension().identifier(), e.toString());
            }
        }

        SurfaceContext surface = new SurfaceContext(minY, maxY, registries.lookupOrThrow(Registries.NOISE));
        Registry<Biome> biomeRegistry = registries.lookupOrThrow(Registries.BIOME);
        RandomSource random = RandomSource.create(0x5EED10D0L);
        Map<Holder<Biome>, BiomeStyle> map = new HashMap<>();
        boolean loggedFailure = false;
        for (Holder.Reference<Biome> holder : biomeRegistry.listElements().toList()) {
            try {
                BiomeStyle style = analyzeBiome(holder, mode, defaultBlock, seaLevel, minY, maxY, surfaceRuleJson, surface, jsonOps, random);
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
            @Nullable JsonObject ruleJson,
            SurfaceContext surface,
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

        EvalResult topRes = evalRule(ruleJson, biome, normalY, 1, 32, false, snowy, seaLevel, surface);
        EvalResult fillerRes = evalRule(ruleJson, biome, normalY - 2, 3, 30, false, snowy, seaLevel, surface);
        EvalResult midHighRes = evalRule(ruleJson, biome, midHighY, 1, 32, false, highSnowy, seaLevel, surface);
        EvalResult highRes = evalRule(ruleJson, biome, highY, 1, 32, false, highSnowy, seaLevel, surface);
        EvalResult waterRes = mode == MODE_NORMAL
                ? evalRule(ruleJson, biome, underwaterY, 1, 32, true, frozenWater, seaLevel, surface)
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

    // ---- SurfaceRules JSON evaluator (supports Vanilla + TerraBlender + modded rules without AW) ----

    private record EvalResult(@Nullable BlockState state, boolean badlands) {
        static final EvalResult NONE = new EvalResult(null, false);
        static final EvalResult BANDS = new EvalResult(Blocks.TERRACOTTA.defaultBlockState(), true);
    }

    /** What the surface rules need to know about the dimension. Noise uses a fixed seed, so the world seed stays private. */
    private static final class SurfaceContext {
        static final int PLACES = 128;
        final int minY;
        final int maxY;
        final Registry<NormalNoise.NoiseParameters> noises;
        final Map<String, double[]> noiseValues = new HashMap<>();
        int place;
        boolean usedNoise;

        SurfaceContext(int minY, int maxY, Registry<NormalNoise.NoiseParameters> noises) {
            this.minY = minY;
            this.maxY = maxY;
            this.noises = noises;
        }

        double noise(@Nullable String id) {
            if (id == null) {
                return 0.0;
            }
            this.usedNoise = true;
            return this.noiseValues.computeIfAbsent(id, k -> {
                double[] values = new double[PLACES];
                Identifier key = Identifier.tryParse(k);
                NormalNoise.NoiseParameters parameters = key != null ? this.noises.getValue(key) : null;
                if (parameters != null) {
                    RandomSource random = RandomSource.create(key.hashCode());
                    NormalNoise noise = NormalNoise.create(random, parameters);
                    for (int i = 0; i < PLACES; i++) {
                        values[i] = noise.getValue(random.nextInt(2_000_000) - 1_000_000, 0.0, random.nextInt(2_000_000) - 1_000_000);
                    }
                }
                return values;
            })[this.place];
        }
    }

    private static EvalResult evalRule(
            @Nullable JsonObject ruleJson,
            Holder<Biome> biome,
            int y,
            int depthAbove,
            int depthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            SurfaceContext surface) {
        // Noise mixes several blocks within a biome: take the one most places get, not the one at noise value 0
        Map<EvalResult, Integer> votes = new LinkedHashMap<>();
        for (int place = 0; place < SurfaceContext.PLACES; place++) {
            surface.place = place;
            surface.usedNoise = false;
            votes.merge(evalRuleJson(ruleJson, biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, 0), 1, Integer::sum);
            if (!surface.usedNoise) {
                break; // Same result everywhere
            }
        }
        return Collections.max(votes.entrySet(), Map.Entry.comparingByValue()).getKey();
    }

    private static EvalResult evalRuleJson(
            @Nullable JsonObject obj,
            Holder<Biome> biome,
            int y,
            int depthAbove,
            int depthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            SurfaceContext surface,
            int depth) {
        if (obj == null || depth > 32) {
            return EvalResult.NONE;
        }
        String type = str(obj, "type");
        if (type == null) {
            return EvalResult.NONE;
        }
        return switch (type) {
            case "minecraft:block" -> {
                BlockState state = parseBlockState(obj.get("result_state"));
                yield state != null ? new EvalResult(state, false) : EvalResult.NONE;
            }
            case "minecraft:bandlands" -> EvalResult.BANDS;
            case "minecraft:sequence" -> {
                JsonElement seq = obj.get("sequence");
                if (seq != null && seq.isJsonArray()) {
                    for (JsonElement child : seq.getAsJsonArray()) {
                        if (child.isJsonObject()) {
                            EvalResult res = evalRuleJson(child.getAsJsonObject(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
                            if (res.state != null || res.badlands) {
                                yield res;
                            }
                        }
                    }
                }
                yield EvalResult.NONE;
            }
            case "minecraft:condition" -> {
                JsonElement cond = obj.get("if_true");
                JsonElement thenRun = obj.get("then_run");
                if (cond != null && cond.isJsonObject() && thenRun != null && thenRun.isJsonObject()
                        && evalConditionJson(cond.getAsJsonObject(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, 0)) {
                    yield evalRuleJson(thenRun.getAsJsonObject(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
                }
                yield EvalResult.NONE;
            }
            default -> {
                // TerraBlender merged rules & similar composite wrappers
                String ns = biome.unwrapKey().map(k -> k.identifier().getNamespace()).orElse("minecraft");
                if (obj.has("sources") && obj.get("sources").isJsonObject()) {
                    JsonElement modRule = obj.getAsJsonObject("sources").get(ns);
                    if (modRule != null && modRule.isJsonObject()) {
                        EvalResult res = evalRuleJson(modRule.getAsJsonObject(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
                        if (res.state != null || res.badlands) {
                            yield res;
                        }
                    }
                }
                if (obj.has("base") && obj.get("base").isJsonObject()) {
                    yield evalRuleJson(obj.getAsJsonObject("base"), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
                }
                yield EvalResult.NONE;
            }
        };
    }

    private static boolean evalConditionJson(
            JsonObject obj,
            Holder<Biome> biome,
            int y,
            int depthAbove,
            int depthBelow,
            boolean underwater,
            boolean cold,
            int seaLevel,
            SurfaceContext surface,
            int depth) {
        if (depth > 16) {
            return false;
        }
        String type = str(obj, "type");
        if (type == null) {
            return false;
        }
        return switch (type) {
            case "minecraft:biome" -> matchesBiomeList(obj.get("biome_is"), biome);
            case "minecraft:not" -> {
                JsonElement inv = obj.get("invert");
                yield inv != null && inv.isJsonObject()
                        && !evalConditionJson(inv.getAsJsonObject(), biome, y, depthAbove, depthBelow, underwater, cold, seaLevel, surface, depth + 1);
            }
            case "minecraft:above_preliminary_surface" -> true;
            case "minecraft:hole", "minecraft:steep" -> false;
            case "minecraft:temperature" -> cold;
            case "minecraft:stone_depth" -> {
                String surfaceType = str(obj, "surface_type");
                int stoneDepth = "ceiling".equals(surfaceType) ? depthBelow : depthAbove;
                int offset = intVal(obj, "offset", 0);
                int surfaceDepth = boolVal(obj, "add_surface_depth", false) ? SURFACE_DEPTH : 0;
                int secondary = intVal(obj, "secondary_depth_range", 0) / 2;
                yield stoneDepth <= 1 + offset + surfaceDepth + secondary;
            }
            case "minecraft:water" -> {
                int offset = intVal(obj, "offset", 0);
                int depthMult = intVal(obj, "surface_depth_multiplier", 0);
                boolean addStone = boolVal(obj, "add_stone_depth", false);
                yield !underwater || y + (addStone ? depthAbove : 0) >= seaLevel + offset + depthMult * SURFACE_DEPTH;
            }
            case "minecraft:y_above" -> {
                int anchorY = resolveAnchor(obj.get("anchor"), surface.minY, surface.maxY);
                int depthMult = intVal(obj, "surface_depth_multiplier", 0);
                boolean addStone = boolVal(obj, "add_stone_depth", false);
                yield y + (addStone ? depthAbove : 0) >= anchorY + depthMult * SURFACE_DEPTH;
            }
            case "minecraft:vertical_gradient" -> {
                int trueY = resolveAnchor(obj.get("true_at_and_below"), surface.minY, surface.maxY);
                int falseY = resolveAnchor(obj.get("false_at_and_above"), surface.minY, surface.maxY);
                if (y <= trueY) {
                    yield true;
                }
                if (y >= falseY) {
                    yield false;
                }
                yield y <= (trueY + falseY) / 2;
            }
            case "minecraft:noise_threshold" -> {
                double minT = doubleVal(obj, "min_threshold", -1.0);
                double maxT = doubleVal(obj, "max_threshold", 1.0);
                double value = surface.noise(str(obj, "noise"));
                yield value >= minT && value <= maxT;
            }
            default -> false;
        };
    }

    private static boolean matchesBiomeList(@Nullable JsonElement elem, Holder<Biome> biome) {
        if (elem == null) {
            return false;
        }
        String biomeId = biome.unwrapKey().map(k -> k.identifier().toString()).orElse("");
        if (elem.isJsonPrimitive()) {
            return matchSingleBiome(elem.getAsString(), biomeId, biome);
        }
        if (elem.isJsonArray()) {
            for (JsonElement item : elem.getAsJsonArray()) {
                if (item.isJsonPrimitive() && matchSingleBiome(item.getAsString(), biomeId, biome)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchSingleBiome(String spec, String biomeId, Holder<Biome> biome) {
        if (spec.startsWith("#")) {
            Identifier tagId = Identifier.tryParse(spec.substring(1));
            return tagId != null && biome.is(TagKey.create(Registries.BIOME, tagId));
        }
        return spec.equals(biomeId);
    }

    private static int resolveAnchor(@Nullable JsonElement elem, int minY, int maxY) {
        if (elem == null || !elem.isJsonObject()) {
            return 0;
        }
        JsonObject o = elem.getAsJsonObject();
        if (o.has("absolute")) {
            return intVal(o, "absolute", 0);
        }
        if (o.has("above_bottom")) {
            return minY + intVal(o, "above_bottom", 0);
        }
        if (o.has("below_top")) {
            return maxY - intVal(o, "below_top", 0);
        }
        return 0;
    }

    private static @Nullable BlockState parseBlockState(@Nullable JsonElement elem) {
        if (elem == null || !elem.isJsonObject()) {
            return null;
        }
        String name = str(elem.getAsJsonObject(), "Name");
        if (name == null) {
            return null;
        }
        Identifier id = Identifier.tryParse(name);
        if (id == null) {
            return null;
        }
        return BuiltInRegistries.BLOCK.getOptional(id).map(Block::defaultBlockState).orElse(null);
    }

    private static @Nullable String str(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsInt() : def;
    }

    private static double doubleVal(JsonObject obj, String key, double def) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsDouble() : def;
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsBoolean() : def;
    }

    // ---- Tree & Fungus analyzer (26.2 ConfiguredFeature API) ----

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
                    double count = estimatePlacementCount(placed.placement());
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
            @Nullable ConfiguredFeature<?, ?> configured,
            double weight,
            List<TreeCandidate> out,
            RegistryOps<JsonElement> jsonOps,
            RandomSource random,
            int depth) {
        if (configured == null || depth > 6 || weight <= 0.001) {
            return;
        }
        FeatureConfiguration config = configured.config();
        if (config instanceof TreeConfiguration tree) {
            BlockState trunk = sampleProvider(tree.trunkProvider, random);
            BlockState leaves = sampleProvider(tree.foliageProvider, random);
            if (!leaves.isAir()) {
                if (trunk.isAir()) {
                    trunk = Blocks.OAK_LOG.defaultBlockState();
                }
                int baseHeight = tree.trunkPlacer != null ? tree.trunkPlacer.getBaseHeight() : 5;
                byte shape = classifyFoliage(tree.foliagePlacer, baseHeight);
                int radius = tree.foliagePlacer != null ? tree.foliagePlacer.foliageRadius(random, baseHeight) : 2;
                out.add(new TreeCandidate(trunk, leaves, shape, weight, Math.max(1, baseHeight), radius));
            }
            return;
        }
        if (config instanceof HugeFungusConfiguration fungus) {
            BlockState stem = fungus.stemState != null ? fungus.stemState : Blocks.AIR.defaultBlockState();
            BlockState hat = fungus.hatState != null ? fungus.hatState : Blocks.AIR.defaultBlockState();
            if (!hat.isAir()) {
                out.add(new TreeCandidate(stem.isAir() ? hat : stem, hat, TREE_FUNGUS, weight, 6, 2));
            }
            return;
        }
        if (config instanceof HugeMushroomFeatureConfiguration mushroom) {
            BlockState stem = sampleProvider(mushroom.stemProvider(), random);
            BlockState cap = sampleProvider(mushroom.capProvider(), random);
            if (!cap.isAir()) {
                out.add(new TreeCandidate(stem.isAir() ? cap : stem, cap, TREE_FUNGUS, weight, 5, 2));
            }
            return;
        }
        if (config instanceof RandomFeatureConfiguration sel) {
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
        if (config instanceof RandomBooleanFeatureConfiguration sel) {
            collectTrees(sel.featureTrue.value().feature().value(), weight * 0.5, out, jsonOps, random, depth + 1);
            collectTrees(sel.featureFalse.value().feature().value(), weight * 0.5, out, jsonOps, random, depth + 1);
            return;
        }
        // Handle SimpleRandomSelector & custom modded selectors via getSubFeatures() or JSON
        List<Holder<ConfiguredFeature<?, ?>>> subs = configured.getSubFeatures().toList();
        if (subs.size() > 1) {
            double share = weight / subs.size();
            for (Holder<ConfiguredFeature<?, ?>> sub : subs) {
                if (sub.value() != configured) {
                    collectTrees(sub.value(), share, out, jsonOps, random, depth + 1);
                }
            }
            return;
        }
        inspectModdedTreeJson(configured, weight, out, jsonOps);
    }

    private static void inspectModdedTreeJson(ConfiguredFeature<?, ?> configured, double weight, List<TreeCandidate> out, RegistryOps<JsonElement> jsonOps) {
        String className = configured.feature().getClass().getName();
        if (className.startsWith("net.minecraft.")) {
            return;
        }
        try {
            JsonElement json = ConfiguredFeature.DIRECT_CODEC.encodeStart(jsonOps, configured).result().orElse(null);
            if (json == null) {
                return;
            }
            BlockState[] found = new BlockState[2];
            scanJsonForTreeBlocks(json, found, 0);
            if (found[0] != null && found[1] != null) {
                out.add(new TreeCandidate(found[0], found[1], TREE_BLOB, weight, 5, 2));
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void scanJsonForTreeBlocks(JsonElement elem, BlockState[] found, int depth) {
        if (depth > 8 || (found[0] != null && found[1] != null)) {
            return;
        }
        if (elem.isJsonObject()) {
            JsonObject obj = elem.getAsJsonObject();
            String name = str(obj, "Name");
            if (name != null) {
                Identifier id = Identifier.tryParse(name);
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

    private static BlockState sampleProvider(@Nullable BlockStateProvider provider, RandomSource random) {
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

    private static double estimatePlacementCount(List<PlacementModifier> modifiers) {
        double count = 1.0;
        RandomSource random = RandomSource.create(0x5EEDL);
        for (PlacementModifier mod : modifiers) {
            try {
                JsonElement json = PlacementModifier.CODEC.encodeStart(JsonOps.INSTANCE, mod).result().orElse(null);
                if (json == null || !json.isJsonObject()) {
                    continue;
                }
                JsonObject obj = json.getAsJsonObject();
                String type = str(obj, "type");
                if (type == null) {
                    continue;
                }
                switch (type) {
                    case "minecraft:count", "minecraft:count_on_every_layer" -> count *= estimateIntProviderJson(obj.get("count"), random);
                    case "minecraft:rarity_filter" -> {
                        int chance = intVal(obj, "chance", 1);
                        if (chance > 0) {
                            count /= chance;
                        }
                    }
                    case "minecraft:noise_based_count" -> {
                        int ratio = intVal(obj, "noise_to_count_ratio", 1);
                        double offset = doubleVal(obj, "noise_offset", 0.0);
                        count *= Math.max(0.25, Math.max(0.0, ratio * (0.35 + offset)));
                    }
                    case "minecraft:noise_threshold_count" -> {
                        int below = intVal(obj, "below_noise", 0);
                        int above = intVal(obj, "above_noise", 0);
                        count *= 0.5 * (below + above);
                    }
                    default -> {
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        return count;
    }

    private static double estimateIntProviderJson(@Nullable JsonElement elem, RandomSource random) {
        if (elem == null) {
            return 1.0;
        }
        if (elem.isJsonPrimitive()) {
            return elem.getAsDouble();
        }
        IntProvider provider = IntProviders.CODEC.parse(JsonOps.INSTANCE, elem).result().orElse(null);
        if (provider != null) {
            return averageIntProvider(provider, random);
        }
        if (elem.isJsonObject()) {
            JsonObject obj = elem.getAsJsonObject();
            JsonObject range = obj.has("value") && obj.get("value").isJsonObject() ? obj.getAsJsonObject("value") : obj;
            if (range.has("mean")) {
                return range.get("mean").getAsDouble();
            }
            if (range.has("min_inclusive") && range.has("max_inclusive")) {
                return 0.5 * (range.get("min_inclusive").getAsDouble() + range.get("max_inclusive").getAsDouble());
            }
            if (obj.has("distribution") && obj.get("distribution").isJsonArray()) {
                JsonArray arr = obj.getAsJsonArray("distribution");
                double wSum = 0.0;
                double vSum = 0.0;
                for (JsonElement item : arr) {
                    if (item.isJsonObject()) {
                        JsonObject entry = item.getAsJsonObject();
                        double w = doubleVal(entry, "weight", 1.0);
                        vSum += w * estimateIntProviderJson(entry.get("data"), random);
                        wSum += w;
                    }
                }
                return wSum > 0 ? vSum / wSum : 1.0;
            }
        }
        return 1.0;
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

    static int stateId(BlockState state) {
        return Block.getId(state);
    }

    static BlockState stateFromId(int id) {
        BlockState state = Block.stateById(id);
        return state != null ? state : Blocks.AIR.defaultBlockState();
    }
}
