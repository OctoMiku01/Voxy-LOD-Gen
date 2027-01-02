package io.github.octomiku01.lodgen;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * Generated LODs kept in the world, so a player who comes later to where others were gets them without building them
 * again. In region files like the game's own (lodgen/cache/&lt;dimension&gt;/terrain and details), compressed. When it
 * grows beyond its size, the regions used longest ago are deleted.
 * <p>
 * The LODs contain the numbers of block states and biomes. Those change when mods add blocks or biomes, and with some
 * mod packs at every start. So each numbering the cache meets is kept by name (lodgen/cache/mappings), each LOD is
 * marked with the numbering it was written with, and LODs of another one are translated when read, see
 * {@link #factoryFor}. Real chunks are not kept here, they are read from the save.
 */
final class LodCache {
    /** Raised when the LOD format changes: the cache is dropped and filled again */
    private static final int FORMAT = 2;
    private static final int MAX_OPEN_FILES = 64;
    private static final int REGION_SHIFT = 5;
    /** Below this share of the size, trimming stops, so it does not run again after every few chunks */
    private static final double TRIM_TO = 0.9;
    private static final String FINGERPRINT_FILE = "fingerprint.txt";
    /**
     * Numberings kept by name, the ones used longest ago go first. With some mod packs every start brings a new one;
     * LODs of a numbering that is gone are built again
     */
    private static final int MAX_MAPPINGS = 64;

    /** The world's name, for the game's region file code */
    private final String levelName;
    private final Path folder;
    private final long maxBytes;
    /** Least recently used first; guarded by this */
    private final LinkedHashMap<Path, RegionFile> open = new LinkedHashMap<>(16, 0.75f, true);
    /** Set by {@link #close}; guarded by this */
    private boolean closed;
    /**
     * Which chunks each region file has, a bit per chunk, by dimension and then by region and kind (see
     * {@link #indexKey}); loaded from the file's header on first use. Guarded by this
     */
    private final Map<ResourceKey<Level>, Long2ObjectOpenHashMap<long[]>> present = new HashMap<>();
    private final Map<ResourceKey<Level>, Path> dimensionFolders = new HashMap<>();
    private volatile long bytes;
    /** The numbering of block states and biomes now, see {@link #mappingId}; written in front of each LOD */
    private final long mapping;
    private final @Nullable RegistryAccess registries;
    /** For LODs of other numberings: what reads them, by numbering; empty if it is not known. Guarded by itself */
    private final Map<Long, Optional<PalettedContainerFactory>> factories = new HashMap<>();
    /** Block states and biomes now, by name; filled when an old numbering is first needed. Guarded by factories */
    private @Nullable Map<String, BlockState> statesByName;
    private @Nullable Map<String, Holder<Biome>> biomesByName;

    /** For tests: LODs of other numberings cannot be read */
    LodCache(String levelName, Path folder, long maxBytes) {
        this(levelName, folder, maxBytes, 0, null);
    }

    private LodCache(String levelName, Path folder, long maxBytes, long mapping, @Nullable RegistryAccess registries) {
        this.levelName = levelName;
        this.folder = folder;
        this.maxBytes = maxBytes;
        this.mapping = mapping;
        this.registries = registries;
    }

    /** A LOD as read from the cache, with the numbering it was written with */
    record Entry(long mapping, byte[] data) {
    }

    /**
     * Opens the cache of this world, and drops it first if it was made with other settings. Keeps the numbering of
     * block states and biomes now by name, so LODs written with it can be read with any later one
     *
     * @param megabytes how large it may grow
     */
    static LodCache open(MinecraftServer server, LodConfig config, int megabytes) {
        Path folder = server.getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("cache");
        String fingerprint = fingerprint(config);
        Path file = folder.resolve(FINGERPRINT_FILE);
        try {
            String old = Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : null;
            if (!fingerprint.equals(old)) {
                if (old != null) {
                    LodGen.LOGGER.info("The LOD cache was made with other {}: starting it again", changed(old, fingerprint));
                }
                deleteContents(folder);
                Files.createDirectories(folder);
                Files.writeString(file, fingerprint, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            LodGen.LOGGER.error("Could not prepare the LOD cache in {}", folder, e);
        }
        Registry<Biome> biomes = server.registryAccess().lookupOrThrow(Registries.BIOME);
        List<String> stateNames = stateNames();
        List<String> biomeNames = biomeNames(biomes);
        long mapping = mappingId(stateNames, biomeNames);
        Path mappingFile = mappingFile(folder, mapping);
        if (!Files.exists(mappingFile)) {
            try {
                Files.createDirectories(mappingFile.getParent());
                boolean others;
                try (Stream<Path> files = Files.list(mappingFile.getParent())) {
                    others = files.findAny().isPresent();
                }
                writeMapping(mappingFile, stateNames, biomeNames);
                if (others) {
                    LodGen.LOGGER.info("Block states or biomes are numbered differently than before (mods added some, or number them anew at "
                            + "every start): LODs from the cache are translated when read");
                }
            } catch (IOException e) {
                LodGen.LOGGER.error("Could not write {}", mappingFile, e);
            }
        }
        touch(mappingFile);
        deleteOldMappings(mappingFile.getParent());
        LodCache cache = new LodCache(server.getWorldData().getLevelName(), folder, (long) megabytes * 1024 * 1024, mapping, server.registryAccess());
        cache.bytes = cache.size();
        return cache;
    }

    /** Block states in the order of their numbers, by the names the save uses (block id and properties) */
    private static List<String> stateNames() {
        List<String> names = new ArrayList<>(Block.BLOCK_STATE_REGISTRY.size());
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            names.add(stateName(state));
        }
        return names;
    }

    /** Not toString: some mods give a block or a property value no toString of its own, and then it differs at every start */
    private static String stateName(BlockState state) {
        StringBuilder name = new StringBuilder(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        char separator = '[';
        for (Property<?> property : state.getProperties()) {
            name.append(separator).append(property.getName()).append('=').append(valueName(state, property));
            separator = ',';
        }
        return separator == ',' ? name.append(']').toString() : name.toString();
    }

    private static List<String> biomeNames(Registry<Biome> registry) {
        List<String> names = new ArrayList<>(registry.size());
        for (int id = 0; id < registry.size(); id++) {
            Biome biome = registry.byId(id);
            Identifier key = biome == null ? null : registry.getKey(biome);
            names.add(key == null ? "" : key.toString());
        }
        return names;
    }

    /** Stands for a numbering: the same names in the same order give the same number */
    private static long mappingId(List<String> stateNames, List<String> biomeNames) {
        long hash = 1125899906842597L;
        for (String name : stateNames) {
            hash = hash * 31 + name.hashCode();
        }
        hash = hash * 31 + stateNames.size();
        for (String name : biomeNames) {
            hash = hash * 31 + name.hashCode();
        }
        return hash * 31 + biomeNames.size();
    }

    private static Path mappingFile(Path folder, long mapping) {
        return folder.resolve("mappings").resolve(Long.toHexString(mapping) + ".txt.gz");
    }

    // The number of block states, their names, the number of biomes, their names: a line each
    private static void writeMapping(Path file, List<String> stateNames, List<String> biomeNames) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(temporary)), StandardCharsets.UTF_8)) {
            out.write(stateNames.size() + "\n");
            for (String name : stateNames) {
                out.write(name + "\n");
            }
            out.write(biomeNames.size() + "\n");
            for (String name : biomeNames) {
                out.write(name + "\n");
            }
        }
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** When a numbering was last used decides which ones {@link #deleteOldMappings} keeps */
    private static void touch(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException e) {
            // Not there, or in use: it is only for deleting old ones
        }
    }

    private static void deleteOldMappings(Path folder) {
        try (Stream<Path> files = Files.list(folder)) {
            List<Path> mappings = files.filter(path -> path.getFileName().toString().endsWith(".txt.gz"))
                    .sorted(Comparator.comparing(LodCache::modifiedAt).reversed()).toList();
            for (int i = MAX_MAPPINGS; i < mappings.size(); i++) {
                Files.deleteIfExists(mappings.get(i));
            }
        } catch (IOException e) {
            LodGen.LOGGER.warn("Could not clean up {}: {}", folder, e.toString());
        }
    }

    /** The numbering LODs written now are marked with */
    long mapping() {
        return this.mapping;
    }

    /**
     * What reads LODs written with another numbering: their numbers stand for the block states and biomes of now with
     * the same names (air and the default biome for those that are gone). LodChunk then writes them anew
     *
     * @return null if that numbering is not known (its file is gone): the LOD is built again then
     */
    @Nullable PalettedContainerFactory factoryFor(long mapping, PalettedContainerFactory now) {
        synchronized (this.factories) {
            Optional<PalettedContainerFactory> known = this.factories.get(mapping);
            if (known == null) {
                known = Optional.ofNullable(this.loadFactory(mapping, now));
                this.factories.put(mapping, known);
            }
            return known.orElse(null);
        }
    }

    private @Nullable PalettedContainerFactory loadFactory(long mapping, PalettedContainerFactory now) {
        if (this.registries == null) {
            return null;
        }
        Path file = mappingFile(this.folder, mapping);
        if (!Files.exists(file)) {
            return null;
        }
        touch(file);
        if (this.statesByName == null) {
            Map<String, BlockState> states = new HashMap<>();
            for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
                states.put(stateName(state), state);
            }
            Registry<Biome> registry = this.registries.lookupOrThrow(Registries.BIOME);
            Map<String, Holder<Biome>> biomes = new HashMap<>();
            for (int id = 0; id < registry.size(); id++) {
                Biome biome = registry.byId(id);
                Identifier key = biome == null ? null : registry.getKey(biome);
                if (key != null) {
                    biomes.put(key.toString(), registry.wrapAsHolder(biome));
                }
            }
            this.statesByName = states;
            this.biomesByName = biomes;
        }
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            int stateCount = Integer.parseInt(in.readLine().trim());
            List<BlockState> stateList = new ArrayList<>(stateCount);
            int missing = 0;
            for (int id = 0; id < stateCount; id++) {
                BlockState state = this.statesByName.get(in.readLine());
                if (state == null) {
                    state = now.defaultBlockState();
                    missing++;
                }
                stateList.add(state);
            }
            int biomeCount = Integer.parseInt(in.readLine().trim());
            List<Holder<Biome>> biomeList = new ArrayList<>(biomeCount);
            for (int id = 0; id < biomeCount; id++) {
                Holder<Biome> biome = this.biomesByName.get(in.readLine());
                biomeList.add(biome != null ? biome : now.defaultBiome());
            }
            if (missing > 0) {
                LodGen.LOGGER.info("{} block states of LODs in the cache are gone, they show as air", missing);
            }
            IdMap<BlockState> states = new FixedSizeIdMap<>(stateList, now.defaultBlockState());
            IdMap<Holder<Biome>> biomes = new FixedSizeIdMap<>(biomeList, now.defaultBiome());
            return new PalettedContainerFactory(Strategy.createForBlockStates(states), now.defaultBlockState(), now.blockStatesContainerCodec(),
                    Strategy.createForBiomes(biomes), now.defaultBiome(), now.biomeContainerCodec());
        } catch (IOException | RuntimeException e) {
            LodGen.LOGGER.warn("Could not read {}, those LODs are built again: {}", file, e.toString());
            return null;
        }
    }

    /**
     * An {@link IdMap} whose {@link #size()} is always the original count of saved IDs rather than the count of
     * distinct surviving values: {@link net.minecraft.core.IdMapper#size()} drops when removed blocks or biomes share
     * the fallback entry, which would shrink the global palette bit width and corrupt cached sections.
     */
    private static final class FixedSizeIdMap<T> implements IdMap<T> {
        private final List<T> byId;
        private final Reference2IntOpenHashMap<T> toId;
        private final T fallback;

        FixedSizeIdMap(List<T> byId, T fallback) {
            this.byId = byId;
            this.fallback = fallback;
            this.toId = new Reference2IntOpenHashMap<>(byId.size());
            this.toId.defaultReturnValue(DEFAULT);
            for (int id = 0; id < byId.size(); id++) {
                this.toId.putIfAbsent(byId.get(id), id);
            }
        }

        @Override
        public int getId(T value) {
            return this.toId.getInt(value);
        }

        @Override
        public @Nullable T byId(int id) {
            return id >= 0 && id < this.byId.size() ? this.byId.get(id) : this.fallback;
        }

        @Override
        public int size() {
            return this.byId.size();
        }

        @Override
        public Iterator<T> iterator() {
            return this.byId.iterator();
        }
    }

    /**
     * The settings that change what the cached LODs contain; the numbering of block states and biomes is not part of
     * it, LODs of another numbering are translated, see {@link #factoryFor}
     */
    private static String fingerprint(LodConfig config) {
        return "format=" + FORMAT + "\nstructures=" + config.structures + "\nkeepUnderground=" + config.keepUnderground + "\n";
    }

    private static <T extends Comparable<T>> String valueName(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    /** Which lines of two fingerprints differ, for the log: "blockStates, biomes" or the like */
    private static String changed(String old, String now) {
        Map<String, String> before = new LinkedHashMap<>();
        for (String line : old.split("\n")) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                before.put(line.substring(0, equals), line.substring(equals + 1));
            }
        }
        List<String> differ = new ArrayList<>();
        for (String line : now.split("\n")) {
            int equals = line.indexOf('=');
            if (equals > 0 && !line.substring(equals + 1).equals(before.get(line.substring(0, equals)))) {
                differ.add(line.substring(0, equals) + " (" + before.get(line.substring(0, equals)) + " -> " + line.substring(equals + 1) + ")");
            }
        }
        return differ.isEmpty() ? "settings" : String.join(", ", differ);
    }

    /** Whether the cache has this chunk's LOD, with features or as terrain only; does not read the LOD itself */
    synchronized boolean has(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features) {
        if (this.closed) {
            return false;
        }
        long[] bits = this.presentIn(dimension, chunkX, chunkZ, features);
        int index = indexInRegion(chunkX, chunkZ);
        return (bits[index >> 6] & 1L << (index & 63)) != 0;
    }

    /** @return the LOD as {@link LodChunk#encoded()} gave it, with its numbering; null if the cache does not have it */
    synchronized @Nullable Entry get(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features) {
        if (this.closed || !this.has(dimension, chunkX, chunkZ, features)) {
            return null;
        }
        Path path = this.file(dimension, chunkX, chunkZ, features);
        try {
            RegionFile region = this.region(dimension, path);
            try (DataInputStream in = region.getChunkDataInputStream(new ChunkPos(chunkX, chunkZ))) {
                return in == null ? null : new Entry(in.readLong(), in.readAllBytes());
            }
        } catch (IOException | RuntimeException e) {
            LodGen.LOGGER.warn("Could not read the LOD of chunk {}, {} from the cache: {}", chunkX, chunkZ, e.toString());
            this.forget(dimension, chunkX, chunkZ, features);
            return null;
        }
    }

    /** Keeps this LOD; one with features replaces the terrain only one of the same chunk */
    synchronized void put(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features, byte[] data) {
        if (this.closed) {
            return;
        }
        Path path = this.file(dimension, chunkX, chunkZ, features);
        ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        try {
            long[] bits = this.presentIn(dimension, chunkX, chunkZ, features);
            RegionFile region = this.region(dimension, path);
            try (DataOutputStream out = region.getChunkDataOutputStream(pos)) {
                out.writeLong(this.mapping);
                out.write(data);
            }
            int index = indexInRegion(chunkX, chunkZ);
            bits[index >> 6] |= 1L << (index & 63);
            this.bytes += data.length / 3; // roughly what it takes compressed; trim counts exactly
            if (features && this.has(dimension, chunkX, chunkZ, false)) {
                this.region(dimension, this.file(dimension, chunkX, chunkZ, false)).clear(pos);
                this.forget(dimension, chunkX, chunkZ, false);
            }
        } catch (IOException | RuntimeException e) {
            LodGen.LOGGER.warn("Could not keep the LOD of chunk {}, {} in the cache: {}", chunkX, chunkZ, e.toString());
        }
    }

    /** How much the cache takes on disk, as of the last {@link #trim} */
    long bytes() {
        return this.bytes;
    }

    long maxBytes() {
        return this.maxBytes;
    }

    /** Deletes the regions used longest ago while the cache is larger than it may be */
    synchronized void trim() {
        if (this.closed) {
            return;
        }
        List<Path> files = this.regionFiles();
        long total = 0;
        for (Path file : files) {
            total += sizeOf(file);
        }
        if (total > this.maxBytes) {
            files.sort(Comparator.comparing(LodCache::modifiedAt));
            long target = (long) (this.maxBytes * TRIM_TO);
            int deleted = 0;
            for (Iterator<Path> it = files.iterator(); it.hasNext() && total > target; ) {
                Path file = it.next();
                long size = sizeOf(file);
                this.closeFile(file);
                try {
                    Files.deleteIfExists(file);
                    total -= size;
                    deleted++;
                } catch (IOException e) {
                    LodGen.LOGGER.warn("Could not delete {} from the LOD cache: {}", file, e.toString());
                }
            }
            // Read again from the headers of what is left
            this.present.clear();
            LodGen.LOGGER.info("The LOD cache reached {} MB: deleted the {} regions used longest ago", this.maxBytes / (1024 * 1024), deleted);
        }
        this.bytes = total;
    }

    synchronized void close() {
        this.closed = true;
        for (RegionFile region : this.open.values()) {
            try {
                region.close();
            } catch (IOException e) {
                LodGen.LOGGER.warn("Could not close {}: {}", region.getPath(), e.toString());
            }
        }
        this.open.clear();
    }

    private RegionFile region(ResourceKey<Level> dimension, Path path) throws IOException {
        RegionFile region = this.open.get(path);
        if (region == null) {
            Files.createDirectories(path.getParent());
            region = new RegionFile(new RegionStorageInfo(this.levelName, dimension, "lodgen_cache"),
                    path, path.getParent(), RegionFileVersion.VERSION_DEFLATE, false);
            this.open.put(path, region);
            // When it was last used decides what trimming deletes first
            Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis()));
            if (this.open.size() > MAX_OPEN_FILES) {
                Iterator<Map.Entry<Path, RegionFile>> eldest = this.open.entrySet().iterator();
                RegionFile closing = eldest.next().getValue();
                eldest.remove();
                closing.close();
            }
        }
        return region;
    }

    private void closeFile(Path path) {
        RegionFile region = this.open.remove(path);
        if (region != null) {
            try {
                region.close();
            } catch (IOException e) {
                LodGen.LOGGER.warn("Could not close {}: {}", path, e.toString());
            }
        }
    }

    private void forget(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features) {
        Long2ObjectOpenHashMap<long[]> regions = this.present.get(dimension);
        long[] bits = regions == null ? null : regions.get(indexKey(chunkX, chunkZ, features));
        if (bits != null) {
            int index = indexInRegion(chunkX, chunkZ);
            bits[index >> 6] &= ~(1L << (index & 63));
        }
    }

    /** The chunks a region file has: its header holds where each chunk is, 0 for none */
    private long[] presentIn(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features) {
        Long2ObjectOpenHashMap<long[]> regions = this.present.computeIfAbsent(dimension, key -> new Long2ObjectOpenHashMap<>());
        long key = indexKey(chunkX, chunkZ, features);
        long[] bits = regions.get(key);
        if (bits == null) {
            bits = new long[1024 / 64];
            Path path = this.file(dimension, chunkX, chunkZ, features);
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
                ByteBuffer header = ByteBuffer.allocate(4096);
                while (header.hasRemaining() && channel.read(header) >= 0) {
                    // read on
                }
                header.flip();
                for (int index = 0; index < 1024 && header.remaining() >= 4; index++) {
                    if (header.getInt() != 0) {
                        bits[index >> 6] |= 1L << (index & 63);
                    }
                }
            } catch (NoSuchFileException e) {
                // Nothing cached there yet
            } catch (IOException e) {
                LodGen.LOGGER.warn("Could not read {}: {}", path, e.toString());
            }
            regions.put(key, bits);
        }
        return bits;
    }

    /** The region and the kind in one number; regions are far from reaching 2^30 */
    private static long indexKey(int chunkX, int chunkZ, boolean features) {
        return LodGenerator.pack(chunkX >> REGION_SHIFT, (chunkZ >> REGION_SHIFT) << 1 | (features ? 1 : 0));
    }

    private Path file(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features) {
        Path dimensionFolder = this.dimensionFolders.computeIfAbsent(dimension, key -> {
            Identifier id = key.identifier();
            return this.folder.resolve(id.getNamespace()).resolve(id.getPath());
        });
        return dimensionFolder.resolve(features ? "details" : "terrain")
                .resolve("r." + (chunkX >> REGION_SHIFT) + "." + (chunkZ >> REGION_SHIFT) + ".mca");
    }

    /** The same order as the game's region files */
    private static int indexInRegion(int chunkX, int chunkZ) {
        return (chunkX & 31) + (chunkZ & 31) * 32;
    }

    private List<Path> regionFiles() {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(this.folder)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(this.folder)) {
            walk.filter(path -> path.getFileName().toString().endsWith(".mca") || path.getFileName().toString().endsWith(".mcc"))
                    .forEach(files::add);
        } catch (IOException | RuntimeException e) {
            LodGen.LOGGER.warn("Could not look through the LOD cache: {}", e.toString());
        }
        return files;
    }

    private long size() {
        long total = 0;
        for (Path file : this.regionFiles()) {
            total += sizeOf(file);
        }
        return total;
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    private static FileTime modifiedAt(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    private static void deleteContents(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(folder)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                if (!path.equals(folder)) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
