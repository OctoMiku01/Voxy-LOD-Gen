package io.github.octomiku01.lodgen;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.Registry;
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
 * The LODs contain the numbers of block states and biomes, which change when mods add blocks or biomes: then the
 * whole cache is dropped, see {@link #fingerprint}. Real chunks are not kept here, they are read from the save.
 */
final class LodCache {
    /** Raised when the LOD format changes: the cache is dropped and filled again */
    private static final int FORMAT = 1;
    private static final int MAX_OPEN_FILES = 64;
    private static final int REGION_SHIFT = 5;
    /** Below this share of the size, trimming stops, so it does not run again after every few chunks */
    private static final double TRIM_TO = 0.9;
    private static final String FINGERPRINT_FILE = "fingerprint.txt";

    /** The world's name, for the game's region file code */
    private final String levelName;
    private final Path folder;
    private final long maxBytes;
    /** Least recently used first; guarded by this */
    private final LinkedHashMap<Path, RegionFile> open = new LinkedHashMap<>(16, 0.75f, true);
    /**
     * Which chunks each region file has, a bit per chunk, by dimension and then by region and kind (see
     * {@link #indexKey}); loaded from the file's header on first use. Guarded by this
     */
    private final Map<ResourceKey<Level>, Long2ObjectOpenHashMap<long[]>> present = new HashMap<>();
    private final Map<ResourceKey<Level>, Path> dimensionFolders = new HashMap<>();
    private volatile long bytes;

    LodCache(String levelName, Path folder, long maxBytes) {
        this.levelName = levelName;
        this.folder = folder;
        this.maxBytes = maxBytes;
    }

    /**
     * Opens the cache of this world, and drops it first if it was made with other blocks, biomes or settings
     *
     * @param megabytes how large it may grow
     */
    static LodCache open(MinecraftServer server, LodConfig config, int megabytes) {
        Path folder = server.getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("cache");
        String fingerprint = fingerprint(server, config);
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
        LodCache cache = new LodCache(server.getWorldData().getLevelName(), folder, (long) megabytes * 1024 * 1024);
        cache.bytes = cache.size();
        return cache;
    }

    /**
     * What the cached LODs depend on: the numbers of block states and biomes in them, and the settings that change
     * what they contain. Block states by their names as the save uses them, not by toString: some mods give a block
     * or a property value no toString of its own, and then it differs at every start
     */
    private static String fingerprint(MinecraftServer server, LodConfig config) {
        long blocks = 1;
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            Identifier block = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            blocks = blocks * 31 + block.toString().hashCode();
            for (Property<?> property : state.getProperties()) {
                blocks = blocks * 31 + property.getName().hashCode();
                blocks = blocks * 31 + valueName(state, property).hashCode();
            }
        }
        Registry<Biome> registry = server.registryAccess().lookupOrThrow(Registries.BIOME);
        long biomes = 1;
        for (int id = 0; id < registry.size(); id++) {
            Biome biome = registry.byId(id);
            Identifier key = biome == null ? null : registry.getKey(biome);
            biomes = biomes * 31 + (key == null ? 0 : key.toString().hashCode());
        }
        return "format=" + FORMAT + "\nblockStates=" + Block.BLOCK_STATE_REGISTRY.size() + ":" + Long.toHexString(blocks)
                + "\nbiomes=" + registry.size() + ":" + Long.toHexString(biomes)
                + "\nstructures=" + config.structures + "\nkeepUnderground=" + config.keepUnderground + "\n";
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
        long[] bits = this.presentIn(dimension, chunkX, chunkZ, features);
        int index = indexInRegion(chunkX, chunkZ);
        return (bits[index >> 6] & 1L << (index & 63)) != 0;
    }

    /** @return the LOD as {@link LodChunk#encoded()} gave it, or null if the cache does not have it */
    synchronized byte @Nullable [] get(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features) {
        if (!this.has(dimension, chunkX, chunkZ, features)) {
            return null;
        }
        Path path = this.file(dimension, chunkX, chunkZ, features);
        try {
            RegionFile region = this.region(dimension, path);
            try (DataInputStream in = region.getChunkDataInputStream(new ChunkPos(chunkX, chunkZ))) {
                return in == null ? null : in.readAllBytes();
            }
        } catch (IOException | RuntimeException e) {
            LodGen.LOGGER.warn("Could not read the LOD of chunk {}, {} from the cache: {}", chunkX, chunkZ, e.toString());
            this.forget(dimension, chunkX, chunkZ, features);
            return null;
        }
    }

    /** Keeps this LOD; one with features replaces the terrain only one of the same chunk */
    synchronized void put(ResourceKey<Level> dimension, int chunkX, int chunkZ, boolean features, byte[] data) {
        Path path = this.file(dimension, chunkX, chunkZ, features);
        ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        try {
            long[] bits = this.presentIn(dimension, chunkX, chunkZ, features);
            RegionFile region = this.region(dimension, path);
            try (DataOutputStream out = region.getChunkDataOutputStream(pos)) {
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
