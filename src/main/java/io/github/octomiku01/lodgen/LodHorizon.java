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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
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
 * <li><b>L4</b> (16 blocks/voxel, 32 x 32 chunks per section): fills the entire {@code horizonRadius} in seconds
 *     with panorama priority across the shared worker budget.</li>
 * <li><b>L3</b> (8 blocks/voxel, 16 x 16 chunks): refines up to 1,024 chunks, written in 2 x 2 sibling groups aligned
 *     to L4 parents.</li>
 * <li><b>L2</b> (4 blocks/voxel, 8 x 8 chunks): refines up to 512 chunks, aligned to L3 parents.</li>
 * <li><b>L1</b> (2 blocks/voxel, 4 x 4 chunks): refines up to 256 chunks, aligned to L2 parents.</li>
 * </ul>
 * Shares an in-memory LRU grid cache across all players on the server and syncs per-dimension biome styles once via
 * {@link HorizonStylesPayload}, keeping CPU and network overhead minimal even on 4-thread servers.
 */
final class LodHorizon {
    private static final int RECENTER_DISTANCE = 32;
    private static final long STATS_INTERVAL_MILLIS = 30_000;
    /** Shared in-memory LRU cache of sampled 32 x 32 coarse grids across all players (~64 MB max) */
    private static final int MAX_CACHED_GRIDS = 8192;
    /** At 2 KB each, enough for one player's whole L2 radius */
    private static final int MAX_L2_HEIGHTS = 8192;
    private static final int FORMAT = 2;
    /** Dimensions with a ceiling are built again once: up to 0.5.15 / 0.4.25 there was rock above it */
    private static final int FORMAT_CEILING = 3;
    private static final long SAVE_INTERVAL_MILLIS = 60_000;
    private static final int MAX_LOGGED_ERRORS = 10;
    private static final int MAX_RECEIPTS = 4096;
    /** How often a finished walk starts over for sections that failed, until the player moves on or comes back */
    private static final int MAX_RETRIES = 2;
    private static final double TOKENS_PER_COLUMN = 8.0;
    /** The most one job costs: the 2 x 2 columns of L3 to L1 */
    private static final double TOKENS_PER_GROUP = 4 * TOKENS_PER_COLUMN;

    private record Pass(int lvl, int maxRadiusChunks) {
    }

    /**
     * Near-first L1 startup followed by full-horizon panorama and progressive outward refinement:
     * 1. Immediate near-field (64 chunks = ~1,024 blocks around the player) steps L4 -&gt; L3 -&gt; L2 -&gt; L1 first
     *    so the area around spawn is sharp 2-block detail right away instead of sitting in chunky L4.
     * 2. Full L4 panorama fills the rest of {@code horizonRadius} (inner 64 chunks already cached in {@code done[4]}).
     * 3. Mid and far rings expand L3 -&gt; L2 -&gt; L1 outward in parallel with ProtoChunk {@code Terrain}/{@code Details}.
     */
    private static final Pass[] PASSES = {
            new Pass(4, 64),
            new Pass(3, 64),
            new Pass(2, 64),
            new Pass(1, 64),
            new Pass(4, Integer.MAX_VALUE),
            new Pass(3, 192),
            new Pass(2, 192),
            new Pass(1, 128),
            new Pass(3, 384),
            new Pass(2, 320),
            new Pass(1, 192),
            new Pass(3, 1024),
    };
    private static final int PANORAMA_LAST_STAGE = 4;
    private static final int NEAR_DETAIL_LAST_STAGE = 7;

    record Target(UUID id, boolean host, ServerLevel level, int chunkX, int chunkZ, @Nullable ServerPlayer player, int radius) {
    }

    record Status(int lvl, int ring, int toRing, int done, double rate, @Nullable String waiting) {
    }

    private record GridKey(ResourceKey<Level> dimension, int lvl, int sx, int sz) {
    }

    /** One player's coarse horizon progress in one dimension */
    private static final class Watcher {
        final ResourceKey<Level> dimension;
        final Path file;
        final int format;
        /** Completed parent/section keys per level (indices 1..4); guarded by LodHorizon */
        final LongOpenHashSet[] done = new LongOpenHashSet[5];
        /** Failed in this walk; the next walk tries them again */
        final LongOpenHashSet[] failed = new LongOpenHashSet[5];
        /** Sent to {@link #receiver}, whose client has not confirmed yet that Voxy took them; not saved */
        final LongOpenHashSet[] sent = new LongOpenHashSet[5];
        /** The player instance the sections in {@link #sent} went to; only for players over the network */
        @Nullable ServerPlayer receiver;
        int retries;
        boolean unsaved;
        boolean started;
        int centerChunkX;
        int centerChunkZ;
        /** Active refinement stage index into {@link #PASSES}; {@code PASSES.length} when all passes are done */
        int passStage;
        int passRing;
        int passIndex;
        int passInFlight;
        BorderBounds border = BorderBounds.EVERYWHERE;
        double tokens;
        long lastRefill;
        /** Tracks which player instance already received HorizonStylesPayload for this dimension */
        @Nullable ServerPlayer styledPlayer;
        /** Only the host; created when first served without loading Voxy on dedicated servers */
        @Nullable CoarseSink sink;
        boolean sinkUnavailable;

        /** The bucket holds at least one job: with a lower limit it takes longer to fill, but it does get full */
        double tokensAt(long now, double limit) {
            double most = Math.max(limit, TOKENS_PER_GROUP);
            return this.lastRefill == 0 ? most : Math.min(most, this.tokens + (now - this.lastRefill) * limit / 1000.0);
        }

        Watcher(ResourceKey<Level> dimension, Path file, int format) {
            this.dimension = dimension;
            this.file = file;
            this.format = format;
            for (int lvl = 1; lvl <= 4; lvl++) {
                this.done[lvl] = new LongOpenHashSet();
                this.failed[lvl] = new LongOpenHashSet();
                this.sent[lvl] = new LongOpenHashSet();
            }
            load(file, format, this.done);
        }

        void resetWalk(int chunkX, int chunkZ) {
            this.started = true;
            this.centerChunkX = chunkX;
            this.centerChunkZ = chunkZ;
            this.passStage = 0;
            this.passRing = 0;
            this.passIndex = 0;
            for (int lvl = 1; lvl <= 4; lvl++) {
                this.failed[lvl].clear();
            }
        }

        /** What was sent before but never confirmed is lost (the player left, or changed the dimension): it is sent again */
        void startReceiving(ServerPlayer player) {
            this.receiver = player;
            for (int lvl = 1; lvl <= 4; lvl++) {
                this.sent[lvl].clear();
            }
            this.started = false;
        }

        boolean skips(int lvl, long key) {
            return this.done[lvl].contains(key) || this.sent[lvl].contains(key) || this.failed[lvl].contains(key);
        }

        boolean hasFailed() {
            for (int lvl = 1; lvl <= 4; lvl++) {
                if (!this.failed[lvl].isEmpty()) {
                    return true;
                }
            }
            return false;
        }

        boolean needsRecenter(Target target, BorderBounds currentBorder) {
            return !this.started
                    || !this.border.covers(currentBorder)
                    || Math.max(Math.abs(target.chunkX() - this.centerChunkX), Math.abs(target.chunkZ() - this.centerChunkZ)) >= RECENTER_DISTANCE;
        }
    }

    /** What came of a job: only {@code DONE} is remembered for good */
    private enum Result { DONE, SENT, FAILED, NOT_NOW }

    private record Receipt(UUID player, HorizonReceiptPayload payload) {
    }

    private record Job(Watcher watcher, Target target, int lvl, int px, int pz, long key) {
    }

    private final LodGenerator generator;
    private final LodConfig config;
    private final int toRing;
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicInteger nextThreadId = new AtomicInteger();
    private volatile boolean running = true;
    private volatile int threadBudget;
    private final AtomicLong coveredChunks = new AtomicLong();
    private final AtomicLong builtSections = new AtomicLong();
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicInteger errors = new AtomicInteger();
    /** Errors in a row while choosing the next section, which would keep the panorama from ever finishing */
    private final AtomicInteger schedulingErrors = new AtomicInteger();
    /** What clients confirmed, not taken in yet */
    private final Queue<Receipt> receipts = new LinkedBlockingQueue<>(MAX_RECEIPTS);

    // Guarded by this
    private final Map<UUID, Map<ResourceKey<Level>, Watcher>> watchers = new HashMap<>();
    /** Where each player over the network got sections last, to notice that they changed the dimension */
    private final Map<UUID, Watcher> receiving = new HashMap<>();
    private int turn;
    private @Nullable String lastWaiting;
    private long lastStats = System.currentTimeMillis();
    private long chunksAtLastStats;
    private long lastSave = System.currentTimeMillis();
    private double rate;
    private long rateTime = System.currentTimeMillis();
    private long rateChunks;

    private final Map<ResourceKey<Level>, LodHorizonSampler.Estimate> estimates = new ConcurrentHashMap<>();
    /** Shared server-side LRU cache of sampled coarse grids, reused across all players & reconnects */
    private final Map<GridKey, LodHorizonSampler.Grid> gridCache = Collections.synchronizedMap(
            new LinkedHashMap<>(512, 0.75F, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<GridKey, LodHorizonSampler.Grid> eldest) {
                    return this.size() > MAX_CACHED_GRIDS;
                }
            });
    /** Heights of L2 sections for L1, which gets there long after {@link #gridCache} dropped them */
    private final Map<GridKey, short[]> l2Heights = Collections.synchronizedMap(
            new LinkedHashMap<>(512, 0.75F, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<GridKey, short[]> eldest) {
                    return this.size() > MAX_L2_HEIGHTS;
                }
            });

    LodHorizon(LodGenerator generator, LodConfig config) {
        this.generator = generator;
        this.config = config;
        this.toRing = config.horizonRadius;
        LodGen.LOGGER.info("Fast coarse horizon up to {} chunks away (L4 -> L3 -> L2 -> L1, shared thread budget + RAM cache)",
                this.toRing);
    }

    /** Called by LodGenerator's unified scheduler to scale horizon workers within the shared thread budget */
    synchronized void setThreadBudget(int wanted) {
        if (!this.running) {
            return;
        }
        this.threads.removeIf(t -> !t.isAlive());
        wanted = Math.max(0, wanted);
        this.threadBudget = wanted;
        while (this.threads.size() < wanted) {
            Thread thread = new LodWorkerThread(this::run, "LodGen-Horizon-" + this.nextThreadId.incrementAndGet());
            thread.setPriority(Thread.MIN_PRIORITY);
            this.threads.add(thread);
            thread.start();
        }
        while (this.threads.size() > wanted) {
            this.threads.removeLast();
        }
    }

    /**
     * Whether the host still needs the initial near-field L1 (64 chunks) + full L4 panorama pass. It is written straight
     * to Voxy, so all threads together finish it within seconds.
     */
    synchronized boolean needsPanorama() {
        return this.needsPanorama(true, 0);
    }

    /**
     * The same for players over the network. How fast they get it is up to {@code maxHorizonChunksPerSecondPerPlayer},
     * not to the threads, so nobody else's LODs may wait for it.
     *
     * @param rightNow only if the limit lets such a player have something now
     */
    synchronized boolean needsRemotePanorama(boolean rightNow) {
        return this.needsPanorama(false, rightNow ? TOKENS_PER_GROUP : 0);
    }

    // Guarded by this
    private boolean needsPanorama(boolean host, double tokens) {
        if (this.schedulingErrors.get() >= MAX_LOGGED_ERRORS) {
            return false;
        }
        List<Target> targets = this.generator.horizonTargets();
        for (Target target : targets) {
            if (target.host() != host) {
                continue;
            }
            Watcher watcher = this.watcherOf(target);
            if (target.host() && (watcher.sinkUnavailable || (watcher.sink != null && watcher.sink.busy()))) {
                continue;
            }
            if (!host && watcher.tokensAt(System.currentTimeMillis(), this.config.maxHorizonChunksPerSecondPerPlayer) < tokens) {
                continue;
            }
            if (watcher.passStage <= PANORAMA_LAST_STAGE || watcher.needsRecenter(target, BorderBounds.of(target.level(), this.config))) {
                return true;
            }
        }
        return false;
    }

    /** Whether any active player is currently sharpening mid-field L3 -> L2 -> L1 around them */
    synchronized boolean needsNearDetail() {
        List<Target> targets = this.generator.horizonTargets();
        for (Target target : targets) {
            Watcher watcher = this.watcherOf(target);
            if (watcher.passStage > PANORAMA_LAST_STAGE && watcher.passStage <= NEAR_DETAIL_LAST_STAGE) {
                return true;
            }
        }
        return false;
    }

    /** Whether any active player still has coarse horizon work (L4..L1) remaining */
    synchronized boolean hasWork() {
        List<Target> targets = this.generator.horizonTargets();
        for (Target target : targets) {
            Watcher watcher = this.watcherOf(target);
            if (watcher.passStage < PASSES.length || watcher.needsRecenter(target, BorderBounds.of(target.level(), this.config))) {
                return true;
            }
        }
        return false;
    }

    private synchronized boolean isActiveThread(Thread thread) {
        return this.running && this.threads.contains(thread);
    }

    void stop() {
        this.running = false;
        List<Thread> toStop;
        synchronized (this) {
            toStop = List.copyOf(this.threads);
            this.threads.clear();
        }
        for (Thread thread : toStop) {
            thread.interrupt();
        }
        for (Thread thread : toStop) {
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        this.save();
        this.gridCache.clear();
        this.l2Heights.clear();
    }

    synchronized Status status(Target target) {
        Watcher watcher = this.watcherOf(target);
        int lvl;
        int ring;
        int passToRing;
        if (!watcher.started) {
            lvl = 4;
            ring = -1;
            passToRing = this.toRing;
        } else if (watcher.passStage >= PASSES.length) {
            lvl = 0;
            ring = this.toRing + 1;
            passToRing = this.toRing;
        } else {
            Pass pass = PASSES[watcher.passStage];
            lvl = pass.lvl();
            passToRing = Math.min(this.toRing, pass.maxRadiusChunks());
            int cellChunks = parentCellChunks(lvl);
            ring = Math.min(passToRing, watcher.passRing * cellChunks);
        }
        this.updateRate();
        int doneChunks = watcher.done[4].size() * 1024;
        return new Status(lvl, ring, passToRing, doneChunks, this.rate, lvl == 0 ? null : this.lastWaiting);
    }

    synchronized void clearAll(MinecraftServer server, UUID id, boolean host) {
        Map<ResourceKey<Level>, Watcher> loaded = this.watchers.getOrDefault(id, Map.of());
        Path root = server.getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("horizon");
        Path folder = host ? root : root.resolve("players").resolve(id.toString());
        for (ResourceKey<Level> key : server.levelKeys()) {
            Watcher watcher = loaded.get(key);
            if (watcher != null) {
                for (int lvl = 1; lvl <= 4; lvl++) {
                    watcher.done[lvl].clear();
                    watcher.sent[lvl].clear();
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
            watcher.sent[lvl].clear();
        }
        watcher.unsaved = true;
        watcher.started = false;
    }

    private void run() {
        Map<ResourceKey<Level>, LodHorizonSampler> samplers = new HashMap<>();
        try {
            while (this.isActiveThread(Thread.currentThread())) {
                @Nullable Job job;
                try {
                    job = this.next();
                    this.schedulingErrors.set(0);
                } catch (RuntimeException e) {
                    if (this.schedulingErrors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                        LodGen.LOGGER.error("Could not schedule next horizon section", e);
                    }
                    Thread.sleep(500);
                    continue;
                }
                if (job == null) {
                    Thread.sleep(100);
                    continue;
                }
                Result result = Result.NOT_NOW;
                try {
                    result = this.build(job, samplers);
                } catch (RuntimeException e) {
                    if (this.errors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                        LodGen.LOGGER.error("Could not build coarse horizon L{} at {}, {}", job.lvl, job.px, job.pz, e);
                    }
                    result = Result.FAILED;
                } finally {
                    this.completeJob(job, result);
                }
            }
        } catch (InterruptedException e) {
            // Stopped
        } catch (Throwable t) {
            LodGen.LOGGER.error("The horizon stopped", t);
        } finally {
            synchronized (this) {
                this.threads.remove(Thread.currentThread());
            }
        }
    }

    private LodHorizonSampler.Grid sampleCached(ServerLevel level, LodHorizonSampler sampler, int lvl, int sx, int sz) {
        GridKey key = new GridKey(level.dimension(), lvl, sx, sz);
        LodHorizonSampler.Grid cached = this.gridCache.get(key);
        if (cached != null) {
            this.cacheHits.incrementAndGet();
            return cached;
        }
        int step = 1 << lvl;
        int sectionShift = lvl + 5;
        LodHorizonSampler.Grid grid = sampler.sampleGrid(sx << sectionShift, sz << sectionShift, step, 32,
                lvl == 1 && sampler.holdsCellCorners(4) ? this.knownFromL2(level, sx, sz) : null);
        this.gridCache.put(key, grid);
        if (lvl == 2 && sampler.holdsCellCorners(step)) {
            short[] heights = new short[grid.heights().length];
            for (int i = 0; i < heights.length; i++) {
                heights[i] = (short) grid.heights()[i];
            }
            this.l2Heights.put(key, heights);
        }
        return grid;
    }

    /** An L1 section interpolates between the heights L2 already sampled, its last row and column may be in the next section */
    private LodHorizonSampler.@Nullable KnownHeights knownFromL2(ServerLevel level, int sx, int sz) {
        int minX = sx >> 1;
        int minZ = sz >> 1;
        short[][] heights = new short[4][];
        boolean any = false;
        for (int i = 0; i < 4; i++) {
            int ox = i & 1;
            int oz = i >> 1;
            if (ox > (sx & 1) || oz > (sz & 1)) {
                continue;
            }
            heights[i] = this.l2Heights.get(new GridKey(level.dimension(), 2, minX + ox, minZ + oz));
            any |= heights[i] != null;
        }
        if (!any) {
            return null;
        }
        return (x, z) -> {
            short[] grid = heights[(x >> 7) - minX + (((z >> 7) - minZ) << 1)];
            return grid == null ? LodHorizonSampler.KnownHeights.UNKNOWN : grid[(x >> 2 & 31) + ((z >> 2 & 31) << 5)];
        };
    }

    private Result build(Job job, Map<ResourceKey<Level>, LodHorizonSampler> samplers) throws InterruptedException {
        ServerLevel level = job.target.level();
        ResourceKey<Level> dim = level.dimension();
        LodHorizonSampler sampler = samplers.computeIfAbsent(dim,
                k -> new LodHorizonSampler(level, this.estimateOf(k)));

        int lvl = job.lvl;
        List<CoarseSink.Column> columns;
        if (lvl == 4) {
            LodHorizonSampler.Grid grid = this.sampleCached(level, sampler, 4, job.px, job.pz);
            columns = List.of(new CoarseSink.Column(job.px, job.pz, grid.heights(), grid.secondaryHeights(), grid.biomes()));
        } else {
            columns = new ArrayList<>(4);
            for (int ox = 0; ox < 2; ox++) {
                for (int oz = 0; oz < 2; oz++) {
                    int sx = (job.px << 1) | ox;
                    int sz = (job.pz << 1) | oz;
                    LodHorizonSampler.Grid grid = this.sampleCached(level, sampler, lvl, sx, sz);
                    columns.add(new CoarseSink.Column(sx, sz, grid.heights(), grid.secondaryHeights(), grid.biomes()));
                }
            }
        }

        if (job.target.host()) {
            CoarseSink sink = job.watcher.sink;
            if (sink == null) {
                return Result.NOT_NOW;
            }
            while (this.running) {
                if (sink.writeGroup(lvl, columns)) {
                    this.builtSections.addAndGet(columns.size());
                    this.coveredChunks.addAndGet(chunksPerJob(lvl));
                    return Result.DONE;
                }
                Thread.sleep(250);
            }
            return Result.NOT_NOW;
        }

        ServerPlayer player = job.target.player();
        if (player == null || player.hasDisconnected() || player.level().dimension() != job.watcher.dimension) {
            return Result.NOT_NOW;
        }
        this.ensureStylesSent(job.watcher, player, level);
        // Older clients do not confirm: for them, sent has to be enough
        boolean confirms = ServerPlayNetworking.canSend(player, HorizonReceiptPayload.TYPE);
        synchronized (this) {
            if (job.watcher.receiver != player) {
                return Result.NOT_NOW;
            }
            if (confirms) {
                // Before sending, as the confirmation may be faster than this thread
                job.watcher.sent[lvl].add(job.key);
            }
        }
        ServerPlayNetworking.send(player, new LodCoarseHorizonPayload(job.watcher.dimension, lvl, sampler.mode(), columns));
        this.builtSections.addAndGet(columns.size());
        this.coveredChunks.addAndGet(chunksPerJob(lvl));
        return confirms ? Result.SENT : Result.DONE;
    }

    /** Another thread may send its first section only after the styles: the client builds sections with what it has */
    private void ensureStylesSent(Watcher watcher, ServerPlayer player, ServerLevel level) {
        // Takes up to a second the first time, so not while holding the lock
        HorizonStyles.DimensionStyles styles = HorizonStyles.of(level);
        synchronized (this) {
            if (watcher.styledPlayer != player) {
                if (ServerPlayNetworking.canSend(player, HorizonStylesPayload.TYPE)) {
                    ServerPlayNetworking.send(player, new HorizonStylesPayload(styles));
                }
                watcher.styledPlayer = player;
            }
        }
    }

    /** Any thread: a player's client confirms sections it wrote to Voxy; what does not fit is just sent again next time */
    void received(UUID player, HorizonReceiptPayload payload) {
        this.receipts.offer(new Receipt(player, payload));
    }

    // Guarded by this
    private void takeReceipts() {
        for (Receipt receipt = this.receipts.poll(); receipt != null; receipt = this.receipts.poll()) {
            Map<ResourceKey<Level>, Watcher> byDimension = this.watchers.get(receipt.player());
            Watcher watcher = byDimension == null ? null : byDimension.get(receipt.payload().dimension());
            if (watcher == null) {
                continue;
            }
            for (HorizonReceiptPayload.Entry entry : receipt.payload().entries()) {
                // Only what was sent counts, whatever a client claims
                if (watcher.sent[entry.level()].remove(entry.key())) {
                    watcher.done[entry.level()].add(entry.key());
                    watcher.unsaved = true;
                }
            }
        }
    }

    private synchronized void completeJob(Job job, Result result) {
        Watcher watcher = job.watcher;
        watcher.passInFlight = Math.max(0, watcher.passInFlight - 1);
        switch (result) {
            case DONE -> {
                watcher.done[job.lvl].add(job.key);
                watcher.unsaved = true;
            }
            case SENT -> {
                // Done once the client confirms it
            }
            case FAILED -> {
                watcher.sent[job.lvl].remove(job.key);
                watcher.failed[job.lvl].add(job.key);
            }
            case NOT_NOW -> watcher.started = false;
        }
    }

    private synchronized @Nullable Job next() {
        List<Target> targets = this.generator.horizonTargets();
        this.takeReceipts();
        this.logStats();
        this.updateRate();
        if (System.currentTimeMillis() - this.lastSave >= SAVE_INTERVAL_MILLIS) {
            this.save();
        }
        String waiting = targets.isEmpty() ? "no players"
                : this.generator.isPaused() ? "paused"
                : this.threadBudget <= 0 ? "shared budget" : null;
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
                watcher.sinkUnavailable = watcher.sink == null;
                if (watcher.sink == null) {
                    return null;
                }
            }
            if (watcher.sink.busy()) {
                return null;
            }
        } else {
            if (target.player() != null && (this.receiving.put(target.id(), watcher) != watcher || watcher.receiver != target.player())) {
                watcher.startReceiving(target.player());
            }
            watcher.tokens = watcher.tokensAt(now, this.config.maxHorizonChunksPerSecondPerPlayer);
            watcher.lastRefill = now;
            if (watcher.tokens < TOKENS_PER_COLUMN) {
                return null;
            }
        }

        BorderBounds border = BorderBounds.of(target.level(), this.config);
        boolean recenter = watcher.needsRecenter(target, border);
        watcher.border = border;
        if (recenter) {
            if (watcher.passInFlight > 0) {
                return null;
            }
            watcher.resetWalk(target.chunkX(), target.chunkZ());
            watcher.retries = 0;
        }

        while (watcher.passStage < PASSES.length) {
            Pass pass = PASSES[watcher.passStage];
            int lvl = pass.lvl();
            int radiusChunks = Math.min(this.toRing, pass.maxRadiusChunks());
            int cellChunks = parentCellChunks(lvl);
            int cellShift = parentCellShift(lvl);
            int maxRing = (radiusChunks + cellChunks - 1) / cellChunks;
            int centerPx = watcher.centerChunkX >> cellShift;
            int centerPz = watcher.centerChunkZ >> cellShift;
            long maxRadiusSq = (long) (radiusChunks + cellChunks) * (radiusChunks + cellChunks);

            if (watcher.passRing > maxRing) {
                if (watcher.passInFlight > 0) {
                    return null;
                }
                watcher.passStage++;
                watcher.passRing = 0;
                watcher.passIndex = 0;
                if (watcher.passStage == PASSES.length && watcher.hasFailed() && watcher.retries < MAX_RETRIES) {
                    watcher.retries++;
                    watcher.resetWalk(watcher.centerChunkX, watcher.centerChunkZ);
                }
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
            if (watcher.skips(lvl, key)) {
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
                    if (watcher.started && watcher.passStage < PASSES.length) {
                        Pass pass = PASSES[watcher.passStage];
                        int maxR = Math.min(this.toRing, pass.maxRadiusChunks());
                        int chunkRing = Math.min(maxR, watcher.passRing * parentCellChunks(pass.lvl()));
                        progress.append(progress.isEmpty() ? "" : ", ")
                                .append("L").append(pass.lvl()).append(" ring ").append(chunkRing).append("/").append(maxR);
                    }
                }
            }
            LodGen.LOGGER.info("Horizon: {} coarse sections ({} chunks covered, {} chunks/s, {} cache hits, {})",
                    this.builtSections.get(), total,
                    (total - this.chunksAtLastStats) * 1000 / (now - this.lastStats),
                    this.cacheHits.get(),
                    progress.isEmpty() ? "done" : progress);
        }
        this.lastStats = now;
        this.chunksAtLastStats = total;
    }

    private Watcher watcherOf(Target target) {
        return this.watchers.computeIfAbsent(target.id(), id -> new HashMap<>())
                .computeIfAbsent(target.level().dimension(), key -> {
                    Identifier id = key.identifier();
                    Path root = target.level().getServer().getWorldPath(LevelResource.ROOT).resolve("lodgen").resolve("horizon");
                    Path folder = target.host() ? root : root.resolve("players").resolve(target.id().toString());
                    return new Watcher(key, folder.resolve(id.getNamespace()).resolve(id.getPath() + ".bin"),
                            target.level().dimensionType().hasCeiling() ? FORMAT_CEILING : FORMAT);
                });
    }

    private static void load(Path file, int format, LongOpenHashSet[] done) {
        if (!Files.exists(file)) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))) {
            if (in.readInt() != format) {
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
        this.takeReceipts();
        for (Map<ResourceKey<Level>, Watcher> byDimension : this.watchers.values()) {
            for (Watcher watcher : byDimension.values()) {
                if (watcher.unsaved) {
                    save(watcher.file, watcher.format, watcher.done);
                    watcher.unsaved = false;
                }
            }
        }
    }

    private static void save(Path file, int format, LongOpenHashSet[] done) {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(temp))))) {
                out.writeInt(format);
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

    private LodHorizonSampler.Estimate estimateOf(ResourceKey<Level> dimension) {
        return this.estimates.computeIfAbsent(dimension, k -> new LodHorizonSampler.Estimate());
    }
}
