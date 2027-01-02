package io.github.octomiku01.lodgen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * {@code /lodgen pregen [radius]}: prepares what the server keeps for all players around a place (where the command
 * runs, the world spawn from the console), so they see it at once when they come: first the structures for the 3D map,
 * then real LODs into the cache (on a dedicated server, up to the LOD radius: with features up to featureRadius, only
 * terrain beyond). The horizon needs no preparing, it comes straight from the world's noise.
 * <p>
 * Runs on half of the generation's threads at the lowest priority and waits while the generation is paused or the
 * server is slow. Both results are kept in the world, so after a restart the same command goes on where it stopped.
 */
final class LodPregen {
    private static final long REPORT_MILLIS = 30_000;
    private static final long STOP_WAIT_MILLIS = 10_000;
    private static final int MAX_LOGGED_ERRORS = 20;
    /** Roughly what a LOD takes in the cache, compressed */
    private static final long BYTES_PER_LOD = 4096;
    private static volatile @Nullable LodPregen current;

    private final MinecraftServer server;
    private final CommandSourceStack source;
    private final LodGenerator generator;
    private final LodConfig config;
    private final ServerLevel level;
    private final int centerX;
    private final int centerZ;
    private final int radius;
    private final BorderBounds border;
    private final int threads;
    private final Object pauseLock = new Object();
    private final AtomicInteger errors = new AtomicInteger();
    private volatile @Nullable Thread mainThread;
    private volatile boolean running = true;
    private volatile String phase = "structures";
    private final AtomicLong done = new AtomicLong();
    private volatile long total;
    private final long startedAt = System.currentTimeMillis();

    // The structure phase: regions still to do, nearest first; guarded by this
    private List<Long> regions = List.of();
    private int nextRegion;
    // The LOD phase without features: a walk through square rings around the center; guarded by this
    private int ring;
    private int ringIndex;
    // The LOD phase: tiles with features still to do, nearest first; guarded by this
    private List<Long> tiles = List.of();
    private int nextTile;
    /** When the current phase started, and how far it was then, for the time left */
    private volatile long phaseStartedAt = System.currentTimeMillis();

    private LodPregen(CommandSourceStack source, LodGenerator generator, LodConfig config, int radius) {
        this.server = source.getServer();
        this.source = source;
        this.generator = generator;
        this.config = config;
        this.level = source.getLevel();
        ChunkPos center = ChunkPos.containing(BlockPos.containing(source.getPosition()));
        this.centerX = center.x();
        this.centerZ = center.z();
        this.radius = radius;
        this.border = BorderBounds.of(this.level, config);
        this.threads = Math.max(1, config.workerThreads() / 2);
    }

    /** The radius the command uses without one: the structures as far as the horizon reaches, else as far as the LODs */
    static int defaultRadius(LodConfig config) {
        return config.structures && config.mapStructures ? Math.max(config.horizonRadius, config.radius) : config.radius;
    }

    static Component start(CommandSourceStack source, @Nullable LodGenerator generator, LodConfig config, int radius) {
        if (generator == null) {
            return LodChat.error("Not running: LOD generation is turned off in the settings");
        }
        boolean structures = config.structures && config.mapStructures;
        if (!structures && !generator.caches()) {
            return LodChat.warning("Nothing to prepare: the LOD cache is off (it needs a dedicated server), and so are structures on the 3D map");
        }
        synchronized (LodPregen.class) {
            if (current != null) {
                return LodChat.warning("Already preparing, /lodgen pregen stop stops it");
            }
            LodPregen pregen = new LodPregen(source, generator, config, radius);
            current = pregen;
            Thread thread = new LodWorkerThread(pregen::run, "LodGen-Pregen");
            pregen.mainThread = thread;
            thread.start();
            List<String> parts = new ArrayList<>();
            if (structures) {
                parts.add("structures");
            }
            if (generator.caches()) {
                parts.add("LODs up to " + Math.min(radius, config.radius) + " chunks");
            }
            String what = String.join(", then ", parts);
            if (!generator.caches()) {
                what += " (real LODs need the LOD cache: a dedicated server with cacheSize above 0)";
            }
            return LodChat.info(String.format("Preparing up to %d chunks around %d, %d in %s with %d threads: %s. Players see it at once when they come",
                    radius, pregen.centerX * 16 + 8, pregen.centerZ * 16 + 8, pregen.level.dimension().identifier(), pregen.threads, what));
        }
    }

    static Component stop() {
        LodPregen pregen = current;
        if (pregen == null) {
            return LodChat.warning("Nothing is being prepared");
        }
        pregen.signalStop();
        return LodChat.success("Stopped; /lodgen pregen goes on from there");
    }

    /** When the server stops or the generation starts over: waits until pregen workers have stopped using the cache */
    static void stopQuietly() {
        LodPregen pregen;
        Thread thread;
        synchronized (LodPregen.class) {
            pregen = current;
            if (pregen == null) {
                return;
            }
            pregen.signalStop();
            thread = pregen.mainThread;
        }
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(STOP_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void signalStop() {
        this.running = false;
        synchronized (this.pauseLock) {
            this.pauseLock.notifyAll();
        }
    }

    /** One line for /lodgen; null when nothing is being prepared */
    static @Nullable String status() {
        LodPregen pregen = current;
        return pregen == null ? null : pregen.progress();
    }

    private String progress() {
        long all = Math.max(1, this.total);
        long done = this.done.get();
        String text = String.format("%s %d / %d (%d%%)", this.phase, done, this.total, done * 100 / all);
        double seconds = (System.currentTimeMillis() - this.phaseStartedAt) / 1000.0;
        if (done > 0 && seconds >= 30 && done < this.total) {
            text += ", " + LodGenerator.timeLeft((this.total - done) * seconds / done) + " left";
        }
        return text;
    }

    private void startPhase(String phase, long total) {
        this.phase = phase;
        this.done.set(0);
        this.total = total;
        this.phaseStartedAt = System.currentTimeMillis();
    }

    private void run() {
        try {
            if (this.config.structures && this.config.mapStructures) {
                this.prepareRegions();
                this.work(this::structureWorker);
            }
            if (this.generator.caches() && this.running) {
                int lodRadius = Math.min(this.radius, this.config.radius);
                int featureRadius = Math.min(this.config.featureRadius, lodRadius);
                this.prepareTiles(featureRadius);
                synchronized (this) {
                    this.ring = 0;
                    this.ringIndex = 0;
                }
                int size = this.config.tileSize;
                this.startPhase("LODs", (long) this.tiles.size() * size * size + this.countChunks(lodRadius) - this.countChunks(featureRadius));
                // About 4 KiB a chunk: beyond the cache size, trimming would delete the first ones again
                long needed = this.countChunks(lodRadius) * BYTES_PER_LOD;
                if (needed > this.generator.cacheMaxBytes()) {
                    this.report(LodChat.warning(String.format("These LODs take about %d MB, more than cacheSize (%d MB): the first ones will be "
                            + "deleted again. Raise cacheSize or use a smaller radius", needed / (1024 * 1024), this.generator.cacheMaxBytes() / (1024 * 1024))));
                }
                this.work(() -> this.lodWorker(lodRadius, featureRadius, size));
            }
            long seconds = (System.currentTimeMillis() - this.startedAt) / 1000;
            this.report(this.running ? LodChat.success(String.format("Prepared up to %d chunks around %d, %d in %d s", this.radius,
                    this.centerX * 16 + 8, this.centerZ * 16 + 8, seconds)) : LodChat.info("Preparing stopped at " + this.progress()));
        } catch (Throwable t) {
            LodGen.LOGGER.error("Preparing failed", t);
            this.report(LodChat.error("Preparing failed: " + t));
        } finally {
            synchronized (LodPregen.class) {
                if (current == this) {
                    current = null;
                }
            }
        }
    }

    /** Runs the task on the threads until they are all done, reporting the progress now and then */
    private void work(Runnable task) throws InterruptedException {
        AtomicInteger number = new AtomicInteger();
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < this.threads; i++) {
            Thread thread = new LodWorkerThread(task, "LodGen-Pregen-" + number.incrementAndGet());
            thread.setPriority(Thread.MIN_PRIORITY);
            thread.start();
            workers.add(thread);
        }
        long lastReport = System.currentTimeMillis();
        for (Thread worker : workers) {
            while (worker.isAlive()) {
                worker.join(1_000);
                if (System.currentTimeMillis() - lastReport >= REPORT_MILLIS) {
                    lastReport = System.currentTimeMillis();
                    this.report(LodChat.info("Preparing: " + this.progress()));
                }
            }
        }
    }

    /** Waits while the generation is paused or the server slow; @return false once stopped */
    private boolean mayGo() {
        while (this.running && (this.generator.isPaused() || this.generator.isThrottled())) {
            synchronized (this.pauseLock) {
                if (!this.running) {
                    return false;
                }
                try {
                    this.pauseLock.wait(500);
                } catch (InterruptedException e) {
                    return false;
                }
            }
        }
        return this.running;
    }

    private void prepareRegions() {
        int regionRadius = (this.radius >> StructureScan.REGION_SHIFT) + 1;
        int cx = this.centerX >> StructureScan.REGION_SHIFT;
        int cz = this.centerZ >> StructureScan.REGION_SHIFT;
        List<Long> todo = new ArrayList<>();
        for (int x = cx - regionRadius; x <= cx + regionRadius; x++) {
            for (int z = cz - regionRadius; z <= cz + regionRadius; z++) {
                long region = LodGenerator.pack(x, z);
                if (this.reachesInto(x, z) && StructureScan.overlaps(this.border, x, z) && !StructureMarkers.isScanned(this.level, region)) {
                    todo.add(region);
                }
            }
        }
        todo.sort(Comparator.comparingLong(region -> {
            long dx = ChunkPos.getX(region) - cx;
            long dz = ChunkPos.getZ(region) - cz;
            return dx * dx + dz * dz;
        }));
        synchronized (this) {
            this.regions = todo;
            this.nextRegion = 0;
        }
        this.startPhase("structures", todo.size());
    }

    /** The tiles with features that reach into featureRadius and the world border, nearest first */
    private void prepareTiles(int featureRadius) {
        int size = this.config.tileSize;
        List<Long> todo = new ArrayList<>();
        if (featureRadius > 0) {
            int minTileX = Math.floorDiv(this.centerX - featureRadius, size);
            int maxTileX = Math.floorDiv(this.centerX + featureRadius, size);
            int minTileZ = Math.floorDiv(this.centerZ - featureRadius, size);
            int maxTileZ = Math.floorDiv(this.centerZ + featureRadius, size);
            for (int tx = minTileX; tx <= maxTileX; tx++) {
                for (int tz = minTileZ; tz <= maxTileZ; tz++) {
                    int minX = tx * size;
                    int minZ = tz * size;
                    if (nearestSquared(minX, minZ, size, this.centerX, this.centerZ) <= (long) featureRadius * featureRadius
                            && this.border.contains(Math.clamp(this.centerX, minX, minX + size - 1), Math.clamp(this.centerZ, minZ, minZ + size - 1))) {
                        todo.add(LodGenerator.pack(minX, minZ));
                    }
                }
            }
        }
        todo.sort(Comparator.comparingLong(tile -> nearestSquared(ChunkPos.getX(tile), ChunkPos.getZ(tile), size, this.centerX, this.centerZ)));
        synchronized (this) {
            this.tiles = todo;
            this.nextTile = 0;
        }
    }

    /** The squared distance from the center to the nearest chunk of a square */
    private static long nearestSquared(int minX, int minZ, int size, int centerX, int centerZ) {
        long dx = Math.max(0, Math.max((long) minX - centerX, centerX - ((long) minX + size - 1)));
        long dz = Math.max(0, Math.max((long) minZ - centerZ, centerZ - ((long) minZ + size - 1)));
        return dx * dx + dz * dz;
    }

    private synchronized long nextTile() {
        return this.nextTile < this.tiles.size() ? this.tiles.get(this.nextTile++) : Long.MIN_VALUE;
    }

    /** First the tiles with features nearest first, then terrain only from featureRadius out to lodRadius */
    private void lodWorker(int lodRadius, int featureRadius, int size) {
        SavedChunks saved = new SavedChunks(DimensionType.getStorageFolder(this.level.dimension(),
                this.server.getWorldPath(LevelResource.ROOT)).resolve("region"));
        while (this.mayGo()) {
            long tile = this.nextTile();
            if (tile == Long.MIN_VALUE) {
                break;
            }
            int minX = ChunkPos.getX(tile);
            int minZ = ChunkPos.getZ(tile);
            try {
                this.generator.pregenerate(this.level, saved, minX, minZ, size, true, () -> !this.running);
            } catch (CancellationException e) {
                return;
            } catch (RuntimeException e) {
                if (!this.running) {
                    return;
                }
                if (this.errors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                    LodGen.LOGGER.error("Could not pregenerate LOD tile {}, {}", minX, minZ, e);
                }
            }
            this.done.addAndGet((long) size * size);
        }
        while (this.mayGo()) {
            long chunk = this.nextChunk(lodRadius, featureRadius);
            if (chunk == Long.MIN_VALUE) {
                return;
            }
            int chunkX = ChunkPos.getX(chunk);
            int chunkZ = ChunkPos.getZ(chunk);
            try {
                this.generator.pregenerate(this.level, saved, chunkX, chunkZ, 1, false, () -> !this.running);
            } catch (CancellationException e) {
                return;
            } catch (RuntimeException e) {
                if (!this.running) {
                    return;
                }
                if (this.errors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                    LodGen.LOGGER.error("Could not pregenerate LOD chunk {}, {}", chunkX, chunkZ, e);
                }
            }
            this.done.incrementAndGet();
        }
    }

    /** Whether the region has a chunk within the radius: its nearest chunk to the center is */
    private boolean reachesInto(int regionX, int regionZ) {
        int size = 1 << StructureScan.REGION_SHIFT;
        long dx = Math.max(0, Math.max((long) (regionX << StructureScan.REGION_SHIFT) - this.centerX, this.centerX - ((long) (regionX << StructureScan.REGION_SHIFT) + size - 1)));
        long dz = Math.max(0, Math.max((long) (regionZ << StructureScan.REGION_SHIFT) - this.centerZ, this.centerZ - ((long) (regionZ << StructureScan.REGION_SHIFT) + size - 1)));
        return dx * dx + dz * dz <= (long) this.radius * this.radius;
    }

    private synchronized long nextRegion() {
        return this.nextRegion < this.regions.size() ? this.regions.get(this.nextRegion++) : Long.MIN_VALUE;
    }

    private void structureWorker() {
        LodStructures finder = new LodStructures(this.level);
        try {
            while (this.mayGo()) {
                long region = this.nextRegion();
                if (region == Long.MIN_VALUE || !StructureScan.scanRegion(finder, this.level, region, () -> this.running)) {
                    return;
                }
                this.done.incrementAndGet();
            }
        } catch (InterruptedException e) {
            // Stopped
        }
    }

    /**
     * The next chunk of the walk within the radius and the world border, nearest first; MIN_VALUE once done
     *
     * @param skipWithin chunks up to this distance are left out (-1 for none)
     */
    private synchronized long nextChunk(int radius, int skipWithin) {
        long radiusSquared = (long) radius * radius;
        long skipSquared = skipWithin < 0 ? -1 : (long) skipWithin * skipWithin;
        long reach = Math.min(radius, this.border.reach(this.centerX, this.centerZ));
        while (this.ring <= reach) {
            int size = Math.max(1, 8 * this.ring);
            if (this.ringIndex >= size) {
                this.ring++;
                this.ringIndex = 0;
                continue;
            }
            int index = this.ringIndex++;
            int dx = 0;
            int dz = 0;
            if (this.ring > 0) {
                int side = index / (2 * this.ring);
                int offset = index % (2 * this.ring);
                switch (side) {
                    case 0 -> { dx = -this.ring + offset; dz = -this.ring; }
                    case 1 -> { dx = this.ring; dz = -this.ring + offset; }
                    case 2 -> { dx = this.ring - offset; dz = this.ring; }
                    default -> { dx = -this.ring; dz = this.ring - offset; }
                }
            }
            int x = this.centerX + dx;
            int z = this.centerZ + dz;
            long distanceSquared = (long) dx * dx + (long) dz * dz;
            if (distanceSquared <= radiusSquared && distanceSquared > skipSquared && this.border.contains(x, z)) {
                return LodGenerator.pack(x, z);
            }
        }
        return Long.MIN_VALUE;
    }

    /** How many chunks a walk up to this radius goes through */
    private long countChunks(int radius) {
        if (radius < 0) {
            return 0;
        }
        long count = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            int x = this.centerX + dx;
            if (x < this.border.minX() || x > this.border.maxX()) {
                continue;
            }
            int half = (int) Math.floor(Math.sqrt((double) radius * radius - (double) dx * dx));
            int minZ = Math.max(this.centerZ - half, this.border.minZ());
            int maxZ = Math.min(this.centerZ + half, this.border.maxZ());
            count += Math.max(0, maxZ - minZ + 1);
        }
        return count;
    }

    private void report(Component message) {
        LodGen.LOGGER.info(message.getString());
        this.server.execute(() -> this.source.sendSuccess(() -> message, true));
    }
}
