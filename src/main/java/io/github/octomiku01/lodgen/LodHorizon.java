package io.github.octomiku01.lodgen;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * Builds fast coarse terrain LODs directly from the world generator's noise (without chunk generation) and writes them
 * straight into Voxy's coarse LOD octree levels (L4 -&gt; L3 -&gt; L2 -&gt; L1).
 * <p>
 * Runs progressively from coarsest to finest around each player:
 * <ul>
 * <li><b>L4</b> (16 blocks/voxel, 32 x 32 chunks per section): fills the entire {@code horizonRadius} in seconds.</li>
 * <li><b>L3</b> (8 blocks/voxel, 16 x 16 chunks): refines up to 1,024 chunks, written in 2 x 2 sibling groups aligned
 *     to L4 parents.</li>
 * <li><b>L2</b> (4 blocks/voxel, 8 x 8 chunks): refines up to 512 chunks, aligned to L3 parents.</li>
 * <li><b>L1</b> (2 blocks/voxel, 4 x 4 chunks): refines up to 256 chunks, aligned to L2 parents.</li>
 * </ul>
 * Real L0 LODs from {@link LodGenerator} (and explored chunks) overwrite coarse LODs seamlessly as they arrive, while
 * {@link VoxyCoarseSink} never overwrites octants that already hold finer data. For multiplayer clients with this mod
 * and Voxy, compact 32 x 32 section grids are sent via {@link LodCoarseHorizonPayload} so no world seed is exposed.
 */
final class LodHorizon {
    /** A player moving this many chunks away restarts the coarse passes around their new position */
    private static final int RECENTER_DISTANCE = 32;
    private static final long STATS_INTERVAL_MILLIS = 30_000;
    /** Shared height cache for legacy chunk sampling (/lodgen pregen) */
    private static final int HEIGHT_CACHE = 200_000;
    /** Maximum chunk radii for the finer coarse-LOD passes (L4 always covers the full horizonRadius) */
    private static final int L3_RADIUS = 1024;
    private static final int L2_RADIUS = 512;
    private static final int L1_RADIUS = 256;
    /** Fine/medium/coarse steps for legacy HorizonStore pregeneration */
    private static final int FINE_DISTANCE = 64;
    private static final int MEDIUM_DISTANCE = 128;
    /** File format for persisted per-player coarse section progress */
    private static final int FORMAT = 2;
    private static final long SAVE_INTERVAL_MILLIS = 60_000;
    private static final int MAX_LOGGED_ERRORS = 10;
    /** Token cost per 32 x 32 coarse section column (~2 KiB) against maxHorizonChunksPerSecondPerPlayer */
    private static final double TOKENS_PER_COLUMN = 8.0;

    /**
     * Someone who gets the horizon: the host (straight into Voxy) or a player with this mod (over the network).
     *
     * @param radius how far their real LODs reach
     */
    record Target(UUID id, boolean host, ServerLevel level, int chunkX, int chunkZ, @Nullable ServerPlayer player, int radius) {
    }

    /**
     * For /lodgen: effective chunk ring reached by the active pass (-1 before starting, &gt; toRing once all passes
     * finish), equivalent chunks covered, effective chunks/s, and why it waits if paused/throttled.
     */
    record Status(int ring, int toRing, int done, double rate, @Nullable String waiting) {
    }

    /** One player's coarse horizon progress in one dimension */
    private static final class Watcher {
        final ResourceKey<Level> dimension;
        final Path file;
        /** Completed parent/section keys per level (indices 1..4); guarded by LodHorizon */
        final LongOpenHashSet[] done = new LongOpenHashSet[5];
        boolean unsaved;
        boolean started;
        int centerChunkX;
        int centerChunkZ;
        /** Active coarse LOD pass: 4 -&gt; 3 -&gt; 2 -&gt; 1 -&gt; 0 (done) */
        int passLvl = 4;
        int passRing;
        int passIndex;
        int passInFlight;
        BorderBounds border = BorderBounds.EVERYWHERE;
        double tokens;
        long lastRefill;
        /** Only the host; created when first served without loading Voxy on dedicated servers */
        @Nullable CoarseSink sink;

        Watcher(ResourceKey<Level> dimension, Path file) {
            this.dimension = dimension;
            this.file = file;
            for (int lvl = 1; lvl <= 4; lvl++) {
                this.done[lvl] = new LongOpenHashSet();
            }
            load(file, this.done);
        }

        void resetWalk(int chunkX, int chunkZ) {
            this.started = true;
            this.centerChunkX = chunkX;
            this.centerChunkZ = chunkZ;
            this.passLvl = 4;
            this.passRing = 0;
            this.passIndex = 0;
        }
    }

    /** One coarse section (at L4) or 2 x 2 sibling group under parent (px, pz) (at L1..L3) */
    private record Job(Watcher watcher, Target target, int lvl, int px, int pz, long key) {
    }

    private final LodGenerator generator;
    private final LodConfig config;
    private final int toRing;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running = true;
    /** Equivalent chunks covered across all coarse passes, for rate reporting */
    private final AtomicLong coveredChunks = new AtomicLong();
    private final AtomicLong builtSections = new AtomicLong();
    private final AtomicInteger errors = new AtomicInteger();

    // Guarded by this
    private final Map<UUID, Map<ResourceKey<Level>, Watcher>> watchers = new HashMap<>();
    private int turn;
    private @Nullable String lastWaiting;
    private long lastStats = System.currentTimeMillis();
    private long chunksAtLastStats;
    private long lastSave = System.currentTimeMillis();
    private double rate;
    private long rateTime = System.currentTimeMillis();
    private long rateChunks;

    private final Map<ResourceKey<Level>, ChunkCache<Integer>> heights = new HashMap<>();
    private final Map<ResourceKey<Level>, LodHorizonSampler.Estimate> estimates = new ConcurrentHashMap<>();
    private final Map<ResourceKey<Level>, HorizonStore> stores = new ConcurrentHashMap<>();

    LodHorizon(LodGenerator generator, LodConfig config) {
        this.generator = generator;
        this.config = config;
        this.toRing = config.horizonRadius;
        this.adjustThreads();
        LodGen.LOGGER.info("Fast coarse horizon up to {} chunks away with {} threads (L4 -> L3 -> L2 -> L1)",
                this.toRing, this.threads.size());
    }

    /** Adjusts the horizon's threads to half of the generation's when the performance preset changes */
    synchronized void adjustThreads() {
        if (!this.running) {
            return;
        }
        int wanted = Math.max(1, this.config.workerThreads() / 2);
        while (this.threads.size() < wanted) {
            Thread thread = new LodWorkerThread(this::run, "LodGen-Horizon-" + (this.threads.size() + 1));
            thread.setPriority(Thread.MIN_PRIORITY);
            this.threads.add(thread);
            thread.start();
        }
        while (this.threads.size() > wanted) {
            this.threads.removeLast();
        }
    }

    private synchronized boolean isActiveThread(Thread thread) {
        return this.running && this.threads.contains(thread);
    }

    void stop() {
        this.running = false;
        for (Thread thread : this.threads) {
            thread.interrupt();
        }
        for (Thread thread : this.threads) {
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        this.save();
    }

    synchronized Status status(Target target) {
        Watcher watcher = this.watcherOf(target);
        int ring;
        if (!watcher.started) {
            ring = -1;
        } else if (watcher.passLvl == 0) {
            ring = this.toRing + 1;
        } else {
            int cellChunks = parentCellChunks(watcher.passLvl);
            ring = Math.min(this.toRing, watcher.passRing * cellChunks);
        }
        this.updateRate();
        int doneChunks = watcher.done[4].size() * 1024;
        return new Status(ring, this.toRing, doneChunks, this.rate, watcher.passLvl == 0 ? null : this.lastWaiting);
    }

    /** Forgets which horizon sections this player got in every dimension, e.g. after Voxy data was deleted */
    synchronized void clearAll(MinecraftServer server, UUID id, boolean host) {
        Map<ResourceKey<Level>, Watcher> loaded = this.watchers.getOrDefault(id, Map.of());
        Path root = server.getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("horizon");
        Path folder = host ? root : root.resolve("players").resolve(id.toString());
        for (ResourceKey<Level> key : server.levelKeys()) {
            Watcher watcher = loaded.get(key);
            if (watcher != null) {
                for (int lvl = 1; lvl <= 4; lvl++) {
                    watcher.done[lvl].clear();
                }
                watcher.unsaved = true;
                watcher.started = false;
            } else {
                Identifier name = key.identifier();
                try {
                    Files.deleteIfExists(folder.resolve(name.getNamespace()).resolve(name.getPath() + ".bin"));
                } catch (IOException e) {
                    LodGen.LOGGER.warn("Could not reset the horizon of {} in {}: {}", id, name, e.toString());
                }
            }
        }
    }

    synchronized void clear(Target target) {
        Watcher watcher = this.watcherOf(target);
        for (int lvl = 1; lvl <= 4; lvl++) {
            watcher.done[lvl].clear();
        }
        watcher.unsaved = true;
        watcher.started = false;
    }

    private void run() {
        Map<ResourceKey<Level>, LodHorizonSampler> samplers = new HashMap<>();
        try {
            while (this.isActiveThread(Thread.currentThread())) {
                @Nullable Job job = this.next();
                if (job == null) {
                    Thread.sleep(150);
                    continue;
                }
                boolean finished = false;
                try {
                    finished = this.build(job, samplers);
                } catch (RuntimeException e) {
                    if (this.errors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                        LodGen.LOGGER.error("Could not build coarse horizon L{} at {}, {}", job.lvl, job.px, job.pz, e);
                    }
                    finished = true;
                } finally {
                    this.completeJob(job, finished);
                }
            }
        } catch (InterruptedException e) {
            // Stopped
        } catch (Throwable t) {
            LodGen.LOGGER.error("The horizon stopped", t);
        }
    }

    private boolean build(Job job, Map<ResourceKey<Level>, LodHorizonSampler> samplers) throws InterruptedException {
        ServerLevel level = job.target.level();
        ResourceKey<Level> dim = level.dimension();
        LodHorizonSampler sampler = samplers.computeIfAbsent(dim,
                k -> new LodHorizonSampler(level, this.heightsOf(k), this.estimateOf(k)));

        int lvl = job.lvl;
        int step = 1 << lvl;
        int sectionShift = lvl + 5;
        List<CoarseSink.Column> columns;
        if (lvl == 4) {
            int originX = job.px << sectionShift;
            int originZ = job.pz << sectionShift;
            LodHorizonSampler.Grid grid = sampler.sampleGrid(originX, originZ, step, 32);
            columns = List.of(new CoarseSink.Column(job.px, job.pz, grid.heights(), grid.biomes()));
        } else {
            columns = new ArrayList<>(4);
            for (int ox = 0; ox < 2; ox++) {
                for (int oz = 0; oz < 2; oz++) {
                    int sx = (job.px << 1) | ox;
                    int sz = (job.pz << 1) | oz;
                    int originX = sx << sectionShift;
                    int originZ = sz << sectionShift;
                    LodHorizonSampler.Grid grid = sampler.sampleGrid(originX, originZ, step, 32);
                    columns.add(new CoarseSink.Column(sx, sz, grid.heights(), grid.biomes()));
                }
            }
        }

        if (job.target.host()) {
            CoarseSink sink = job.watcher.sink;
            if (sink == null) {
                return false;
            }
            while (this.running) {
                if (sink.writeGroup(lvl, columns)) {
                    this.builtSections.addAndGet(columns.size());
                    this.coveredChunks.addAndGet(chunksPerJob(lvl));
                    return true;
                }
                Thread.sleep(250);
            }
            return false;
        }

        ServerPlayer player = job.target.player();
        if (player == null || player.hasDisconnected() || player.level().dimension() != job.watcher.dimension) {
            return false;
        }
        ServerPlayNetworking.send(player, new LodCoarseHorizonPayload(job.watcher.dimension, lvl, columns));
        this.builtSections.addAndGet(columns.size());
        this.coveredChunks.addAndGet(chunksPerJob(lvl));
        return true;
    }

    private synchronized void completeJob(Job job, boolean finished) {
        job.watcher.passInFlight = Math.max(0, job.watcher.passInFlight - 1);
        if (finished) {
            job.watcher.done[job.lvl].add(job.key);
            job.watcher.unsaved = true;
        } else {
            // Delivery failed (e.g. player disconnected or Voxy restarting): re-walk on next tick
            job.watcher.started = false;
        }
    }

    /** The next coarse job to run, or null while paused, throttled, busy, or all passes done */
    private synchronized @Nullable Job next() {
        List<Target> targets = this.generator.horizonTargets();
        this.logStats();
        this.updateRate();
        if (System.currentTimeMillis() - this.lastSave >= SAVE_INTERVAL_MILLIS) {
            this.save();
        }
        String waiting = targets.isEmpty() ? "no players"
                : this.generator.isPaused() ? "paused"
                : this.generator.isThrottled() ? "slowed down" : null;
        if (waiting != null && !waiting.equals(this.lastWaiting)) {
            LodGen.LOGGER.info("Horizon waits: {}", waiting);
        }
        this.lastWaiting = waiting;
        if (waiting != null) {
            return null;
        }
        long now = System.currentTimeMillis();
        for (int k = 0; k < targets.size(); k++) {
            Target target = targets.get((this.turn + k) % targets.size());
            @Nullable Job job = this.nextFor(target, now);
            if (job != null) {
                this.turn = (this.turn + k + 1) % targets.size();
                return job;
            }
        }
        return null;
    }

    // Guarded by this
    private @Nullable Job nextFor(Target target, long now) {
        Watcher watcher = this.watcherOf(target);
        if (target.host()) {
            if (watcher.sink == null) {
                watcher.sink = VoxyCoarseSink.create(target.level());
                if (watcher.sink == null) {
                    return null;
                }
            }
            if (watcher.sink.busy()) {
                return null;
            }
        } else {
            double limit = this.config.maxHorizonChunksPerSecondPerPlayer;
            watcher.tokens = watcher.lastRefill == 0 ? limit
                    : Math.min(limit, watcher.tokens + (now - watcher.lastRefill) * limit / 1000.0);
            watcher.lastRefill = now;
            if (watcher.tokens < TOKENS_PER_COLUMN) {
                return null;
            }
        }

        BorderBounds border = BorderBounds.of(target.level(), this.config);
        boolean borderGrew = !watcher.border.covers(border);
        watcher.border = border;
        if (!watcher.started || borderGrew
                || Math.max(Math.abs(target.chunkX() - watcher.centerChunkX), Math.abs(target.chunkZ() - watcher.centerChunkZ)) >= RECENTER_DISTANCE) {
            if (watcher.passInFlight > 0) {
                return null;
            }
            watcher.resetWalk(target.chunkX(), target.chunkZ());
        }

        while (watcher.passLvl >= 1) {
            int lvl = watcher.passLvl;
            int radiusChunks = this.radiusForPass(lvl);
            int cellChunks = parentCellChunks(lvl);
            int cellShift = parentCellShift(lvl);
            int maxRing = (radiusChunks + cellChunks - 1) / cellChunks;
            int centerPx = watcher.centerChunkX >> cellShift;
            int centerPz = watcher.centerChunkZ >> cellShift;
            long maxRadiusSq = (long) (radiusChunks + cellChunks) * (radiusChunks + cellChunks);

            if (watcher.passRing > maxRing) {
                // Wait for all in-flight jobs of this pass to finish before advancing to the next finer pass
                if (watcher.passInFlight > 0) {
                    return null;
                }
                watcher.passLvl--;
                watcher.passRing = 0;
                watcher.passIndex = 0;
                continue;
            }

            int px;
            int pz;
            if (watcher.passRing == 0) {
                px = centerPx;
                pz = centerPz;
                watcher.passRing = 1;
                watcher.passIndex = 0;
            } else {
                int r = watcher.passRing;
                int side = 2 * r;
                int i = watcher.passIndex;
                if (i < side) {
                    px = centerPx - r + i;
                    pz = centerPz - r;
                } else if (i < 2 * side) {
                    px = centerPx + r;
                    pz = centerPz - r + (i - side);
                } else if (i < 3 * side) {
                    px = centerPx + r - (i - 2 * side);
                    pz = centerPz + r;
                } else {
                    px = centerPx - r;
                    pz = centerPz + r - (i - 3 * side);
                }
                if (++watcher.passIndex >= 4 * side) {
                    watcher.passIndex = 0;
                    watcher.passRing++;
                }
            }

            long key = LodGenerator.pack(px, pz);
            if (watcher.done[lvl].contains(key)) {
                continue;
            }
            int midChunkX = (px << cellShift) + (cellChunks >> 1);
            int midChunkZ = (pz << cellShift) + (cellChunks >> 1);
            long dx = midChunkX - watcher.centerChunkX;
            long dz = midChunkZ - watcher.centerChunkZ;
            if (dx * dx + dz * dz > maxRadiusSq) {
                continue;
            }
            if (!cellTouchesBorder(border, px << cellShift, pz << cellShift, cellChunks)) {
                continue;
            }
            if (!target.host()) {
                int cols = lvl == 4 ? 1 : 4;
                double cost = cols * TOKENS_PER_COLUMN;
                if (watcher.tokens < cost) {
                    // Put this cell back and wait for token refill
                    if (watcher.passRing == 1 && watcher.passIndex == 0 && px == centerPx && pz == centerPz) {
                        watcher.passRing = 0;
                    } else if (watcher.passIndex == 0) {
                        watcher.passRing--;
                        watcher.passIndex = Math.max(0, 8 * watcher.passRing - 1);
                    } else {
                        watcher.passIndex--;
                    }
                    return null;
                }
                watcher.tokens -= cost;
            }
            watcher.passInFlight++;
            return new Job(watcher, target, lvl, px, pz, key);
        }
        return null;
    }

    private int radiusForPass(int lvl) {
        return switch (lvl) {
            case 4 -> this.toRing;
            case 3 -> Math.min(this.toRing, L3_RADIUS);
            case 2 -> Math.min(this.toRing, L2_RADIUS);
            default -> Math.min(this.toRing, L1_RADIUS);
        };
    }

    /** Chunk width of one job cell: L4 = 32 chunks (1 L4 section), L3 = 32 (4 L3 under 1 L4), L2 = 16, L1 = 8 */
    private static int parentCellShift(int lvl) {
        return lvl == 4 ? 5 : lvl + 2;
    }

    private static int parentCellChunks(int lvl) {
        return 1 << parentCellShift(lvl);
    }

    private static long chunksPerJob(int lvl) {
        long side = parentCellChunks(lvl);
        return side * side;
    }

    private static boolean cellTouchesBorder(BorderBounds border, int minChunkX, int minChunkZ, int size) {
        int maxChunkX = minChunkX + size - 1;
        int maxChunkZ = minChunkZ + size - 1;
        int midX = minChunkX + (size >> 1);
        int midZ = minChunkZ + (size >> 1);
        return border.contains(midX, midZ)
                || border.contains(minChunkX, minChunkZ)
                || border.contains(maxChunkX, minChunkZ)
                || border.contains(minChunkX, maxChunkZ)
                || border.contains(maxChunkX, maxChunkZ);
    }

    /** For the 3D map's progress view: whether the player has coarse horizon coverage at this chunk */
    synchronized boolean isDone(Target target, long chunk) {
        Map<ResourceKey<Level>, Watcher> byDimension = this.watchers.get(target.id());
        Watcher watcher = byDimension == null ? null : byDimension.get(target.level().dimension());
        if (watcher == null) {
            return false;
        }
        int cx = (int) chunk;
        int cz = (int) (chunk >>> 32);
        return watcher.done[4].contains(LodGenerator.pack(cx >> 5, cz >> 5));
    }

    /** The grid of legacy samples at this distance (squared, in chunks) from the player */
    static int stepFor(long distanceSquared) {
        return distanceSquared <= (long) FINE_DISTANCE * FINE_DISTANCE ? 4
                : distanceSquared <= (long) MEDIUM_DISTANCE * MEDIUM_DISTANCE ? 8 : 16;
    }

    /** For /lodgen pregen: one per thread */
    LodHorizonSampler newSampler(ServerLevel level) {
        return new LodHorizonSampler(level, this.heightsOf(level.dimension()), this.estimateOf(level.dimension()));
    }

    /** For /lodgen pregen: populates HorizonStore for older clients / pregeneration */
    boolean pregenerate(ServerLevel level, LodHorizonSampler sampler, int chunkX, int chunkZ, int step) {
        HorizonStore store = this.storeOf(level);
        if (store.get(chunkX, chunkZ, step) != null) {
            return false;
        }
        store.put(chunkX, chunkZ, sampler.sample(chunkX, chunkZ, step));
        return true;
    }

    private void updateRate() {
        long now = System.currentTimeMillis();
        if (now - this.rateTime >= 3_000) {
            long total = this.coveredChunks.get();
            double latest = (total - this.rateChunks) * 1000.0 / (now - this.rateTime);
            this.rate = this.rate == 0 ? latest : (this.rate + latest) / 2;
            this.rateTime = now;
            this.rateChunks = total;
        }
    }

    private void logStats() {
        long now = System.currentTimeMillis();
        if (now - this.lastStats < STATS_INTERVAL_MILLIS) {
            return;
        }
        long total = this.coveredChunks.get();
        if (total != this.chunksAtLastStats) {
            StringBuilder progress = new StringBuilder();
            for (Map<ResourceKey<Level>, Watcher> byDimension : this.watchers.values()) {
                for (Watcher watcher : byDimension.values()) {
                    if (watcher.started && watcher.passLvl >= 1) {
                        int chunkRing = Math.min(this.toRing, watcher.passRing * parentCellChunks(watcher.passLvl));
                        progress.append(progress.isEmpty() ? "" : ", ")
                                .append("L").append(watcher.passLvl).append(" ring ").append(chunkRing);
                    }
                }
            }
            LodGen.LOGGER.info("Horizon: {} coarse sections ({} chunks covered, {} chunks/s, {})",
                    this.builtSections.get(), total,
                    (total - this.chunksAtLastStats) * 1000 / (now - this.lastStats),
                    progress.isEmpty() ? "done" : progress);
        }
        this.lastStats = now;
        this.chunksAtLastStats = total;
    }

    // Guarded by this
    private Watcher watcherOf(Target target) {
        return this.watchers.computeIfAbsent(target.id(), id -> new HashMap<>())
                .computeIfAbsent(target.level().dimension(), key -> {
                    Identifier id = key.identifier();
                    Path root = target.level().getServer().getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("horizon");
                    Path folder = target.host() ? root : root.resolve("players").resolve(target.id().toString());
                    return new Watcher(key, folder.resolve(id.getNamespace()).resolve(id.getPath() + ".bin"));
                });
    }

    private static void load(Path file, LongOpenHashSet[] done) {
        if (!Files.exists(file)) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))) {
            if (in.readInt() != FORMAT) {
                return;
            }
            for (int lvl = 1; lvl <= 4; lvl++) {
                int count = in.readInt();
                for (int i = 0; i < count; i++) {
                    done[lvl].add(in.readLong());
                }
            }
        } catch (IOException e) {
            LodGen.LOGGER.warn("Could not read {}, the horizon is built again", file, e);
            for (int lvl = 1; lvl <= 4; lvl++) {
                done[lvl].clear();
            }
        }
    }

    private synchronized void save() {
        this.lastSave = System.currentTimeMillis();
        for (Map<ResourceKey<Level>, Watcher> byDimension : this.watchers.values()) {
            for (Watcher watcher : byDimension.values()) {
                if (watcher.unsaved) {
                    save(watcher.file, watcher.done);
                    watcher.unsaved = false;
                }
            }
        }
        for (HorizonStore store : this.stores.values()) {
            store.save();
        }
    }

    private static void save(Path file, LongOpenHashSet[] done) {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(temp))))) {
                out.writeInt(FORMAT);
                for (int lvl = 1; lvl <= 4; lvl++) {
                    out.writeInt(done[lvl].size());
                    for (LongIterator it = done[lvl].iterator(); it.hasNext(); ) {
                        out.writeLong(it.nextLong());
                    }
                }
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LodGen.LOGGER.error("Could not save {}", file, e);
        }
    }

    private ChunkCache<Integer> heightsOf(ResourceKey<Level> dimension) {
        synchronized (this.heights) {
            return this.heights.computeIfAbsent(dimension, k -> new ChunkCache<>(HEIGHT_CACHE));
        }
    }

    private LodHorizonSampler.Estimate estimateOf(ResourceKey<Level> dimension) {
        return this.estimates.computeIfAbsent(dimension, k -> new LodHorizonSampler.Estimate());
    }

    private HorizonStore storeOf(ServerLevel level) {
        return this.stores.computeIfAbsent(level.dimension(), key -> {
            Identifier id = key.identifier();
            Path folder = level.getServer().getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("samples")
                    .resolve(id.getNamespace()).resolve(id.getPath());
            return new HorizonStore(level, folder, Math.max(64, this.toRing / 2));
        });
    }
}
