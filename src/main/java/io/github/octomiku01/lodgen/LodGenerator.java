package io.github.octomiku01.lodgen;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * Picks the chunks around each player that still need an LOD, nearest first, builds them on a worker pool and
 * delivers them: straight to Voxy for the player hosting a single player world, over the network to every other
 * player whose client has this mod and Voxy. A chunk several players need is built once.
 * <p>
 * Threads: the server thread only publishes where the players are ({@link #onServerTick}); one scheduler thread walks
 * outward from each of them in square rings and hands chunks to the workers; the workers build and deliver them.
 */
final class LodGenerator {
    private static final long SAVE_INTERVAL_MILLIS = 60_000;
    private static final long STATS_INTERVAL_MILLIS = 10_000;
    /**
     * The speed shown is the average over this long: chunks with features are finished a whole tile at a time, which
     * can take longer than the stats interval
     */
    private static final long RATE_WINDOW_MILLIS = 60_000;
    private static final long RETRY_MILLIS = 2_000;
    /** How often the time left is estimated; it looks at every chunk still to come, see {@link #workLeft} */
    private static final long ESTIMATE_INTERVAL_MILLIS = 30_000;
    /** Beyond this many chunks in the radius, the time left is estimated from a grid of samples */
    private static final int MAX_ESTIMATE_SAMPLES = 100_000;
    /** Moving this many chunks restarts the search at the player, so nearby gaps are filled first */
    private static final int RESCAN_DISTANCE = 8;
    private static final int MAX_LOGGED_ERRORS = 10;
    /** No chunk handed out for this long counts as done, see {@link #idle} */
    private static final long IDLE_MILLIS = 3_000;
    /** A generator other than the noise based one that fails this often before it ever worked is given up */
    private static final int MAX_FAILURES_OF_UNKNOWN_GENERATOR = 8;
    /** Players without a profile, e.g. the benchmark, share this id */
    private static final UUID NO_PLAYER = new UUID(0, 0);
    /** The most the 3D map may ask for around where it looks, in chunks */
    private static final int MAX_FOCUS_RADIUS = 64;
    /** The map sends where it looks every second while open; without that for this long it counts as closed */
    private static final long FOCUS_TIMEOUT_MILLIS = 5_000;
    /** How often players with the 3D map open get the structures around, and how many at most each time */
    private static final long STRUCTURES_INTERVAL_MILLIS = 1_000;
    private static final int MAX_STRUCTURES_PER_SECOND = 256;
    /** The 3D map's progress view: how often it is sent, how long after the last ask, its cells a side and reach */
    private static final long PROGRESS_INTERVAL_MILLIS = 3_000;
    private static final long PROGRESS_ASK_TIMEOUT_MILLIS = 6_000;
    private static final int PROGRESS_CELLS = 256;
    private static final int MAX_PROGRESS_RADIUS = 4096;
    /** Moving the map this many chunks restarts the search at the new place */
    static final int FOCUS_MOVE = 4;

    /**
     * Where a player who gets LODs is; published by the server thread. While their 3D map is open, focusRadius is
     * above 0 and the chunks around where it looks come first. Operators (and the host) get the whole radius and
     * mapRadius, other players perhaps less, see {@link LodConfig#radiusFor}.
     */
    private record Viewer(UUID id, String name, boolean host, ServerLevel level, int chunkX, int chunkZ, float yaw, int viewDistance,
            @Nullable ServerPlayer player, int focusX, int focusZ, int focusRadius, boolean fullReach, int radius, int mapRadius) {
    }

    /** @param version see StructureMarkers#tooCommonVersion: when it changes, the player gets them all again */
    private record SentStructures(ResourceKey<Level> dimension, int version, LongOpenHashSet chunks) {
    }

    /** Where the 3D map of a player looks, as they sent it */
    private record MapFocus(ResourceKey<Level> dimension, int chunkX, int chunkZ, int radius, long time) {
    }

    /** A walk through square rings around a player, see {@link #walk} */
    private static final class Cursor {
        int ring = -1;
        int ringIndex;
        /** Where on the current ring the player looks; the ring is walked outward from there to both sides */
        int ringStart;
        volatile int shownRing = -1;

        void start(int ring, float yaw) {
            this.ring = ring;
            this.ringIndex = 0;
            this.ringStart = ringIndexToward(yaw, ring);
        }
    }

    /**
     * One player's progress in one dimension: which chunks they got with features, and which only as terrain (those
     * are sent again with features once the player comes close enough).
     */
    private static final class Progress {
        /** Marks the file format that stores both sets; older files only have terrain LODs */
        private static final int FORMAT_TWO_LEVELS = -2;
        /** Also stores which version of each real chunk the player got */
        private static final int FORMAT_SAVED_CHUNKS = -3;
        /** Also stores the content of those versions */
        private static final int FORMAT_SAVED_CONTENT = -4;

        final Path file;
        final LongOpenHashSet done = new LongOpenHashSet(); // with features; guarded by itself
        final LongOpenHashSet doneTerrain = new LongOpenHashSet(); // terrain only; guarded by done
        /** Real chunks the player got, with the time they were saved then; guarded by done */
        final Long2IntOpenHashMap savedSent = new Long2IntOpenHashMap();
        /** What those real chunks contained ({@link LodChunk#contentHash()}); guarded by done */
        final Long2LongOpenHashMap savedContent = new Long2LongOpenHashMap();
        volatile boolean dirty;
        /** Set by workers to restart the search at the player */
        volatile boolean rescan;
        volatile long pausedUntil;
        // scheduler thread only
        /** The view distance the walks left out, see {@link #queueNext} */
        int viewDistance;
        int centerX;
        int centerZ;
        /** Terrain everywhere; in the single pass also the details up to featureRadius */
        final Cursor terrain = new Cursor();
        /** The details up to featureRadius, when terrain comes first */
        final Cursor details = new Cursor();
        /** Terrain around where the 3D map looks, while it is open */
        final Cursor focus = new Cursor();
        /** Whether they get the horizon, which has trees, so bare terrain must not replace it; scheduler thread only */
        volatile boolean horizon;
        int focusX;
        int focusZ;
        int focusRadius;
        /** The world border the walks were made for; when it grows, they start again for the new chunks */
        BorderBounds border = BorderBounds.EVERYWHERE;
        double tokens;
        long lastRefill;
        /** Roughly how long until terrain and details reach the radius, in seconds; -1 while unknown */
        volatile double secondsLeft = -1;

        Progress(Path file, @Nullable Path legacyFile) {
            this.file = file;
            if (!Files.exists(file) && legacyFile != null && Files.exists(legacyFile)) {
                try {
                    Files.createDirectories(file.getParent());
                    Files.move(legacyFile, file);
                } catch (IOException e) {
                    LodGen.LOGGER.warn("Could not move {} to {}", legacyFile, file, e);
                }
            }
            this.load();
        }

        /**
         * @param features whether the LOD must include features; a terrain-only one is good enough otherwise
         */
        boolean isDone(long key, boolean features) {
            synchronized (this.done) {
                return this.done.contains(key) || !features && this.doneTerrain.contains(key);
            }
        }

        void markDone(long key, boolean features) {
            synchronized (this.done) {
                if (features) {
                    // The terrain preview is replaced, so each chunk counts once
                    this.done.add(key);
                    this.doneTerrain.remove(key);
                } else {
                    this.doneTerrain.add(key);
                }
            }
            this.dirty = true;
        }

        /** Whether the player got this real chunk as it was saved at that time, or newer */
        boolean hasSaved(long key, int savedAt) {
            synchronized (this.done) {
                return this.savedSent.get(key) >= savedAt;
            }
        }

        void markSaved(long key, int savedAt, long content) {
            synchronized (this.done) {
                this.savedSent.put(key, savedAt);
                this.savedContent.put(key, content);
            }
            this.dirty = true;
        }

        /** Whether the player already has this content for the real chunk, from an earlier version */
        boolean hasSavedContent(long key, long content) {
            synchronized (this.done) {
                return content != 0 && this.savedContent.get(key) == content;
            }
        }

        int doneCount() {
            synchronized (this.done) {
                return this.done.size() + this.doneTerrain.size() + this.savedSent.size();
            }
        }

        void clear() {
            synchronized (this.done) {
                this.done.clear();
                this.doneTerrain.clear();
                this.savedSent.clear();
                this.savedContent.clear();
            }
            this.dirty = true;
            this.rescan = true;
        }

        private void load() {
            if (!Files.exists(this.file)) {
                return;
            }
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(this.file)))) {
                int first = in.readInt();
                if (first == FORMAT_TWO_LEVELS || first == FORMAT_SAVED_CHUNKS || first == FORMAT_SAVED_CONTENT) {
                    readSet(in, this.done, in.readInt());
                    readSet(in, this.doneTerrain, in.readInt());
                    if (first != FORMAT_TWO_LEVELS) {
                        int count = in.readInt();
                        for (int i = 0; i < count; i++) {
                            long key = in.readLong();
                            this.savedSent.put(key, in.readInt());
                            if (first == FORMAT_SAVED_CONTENT) {
                                this.savedContent.put(key, in.readLong());
                            }
                        }
                    }
                } else {
                    // Written before features existed: all of them are terrain only
                    readSet(in, this.doneTerrain, first);
                }
                // Files from before terrain previews were dropped once replaced
                this.doneTerrain.removeAll(this.done);
            } catch (IOException e) {
                LodGen.LOGGER.error("Could not read {}, LODs will be generated again", this.file, e);
                this.done.clear();
                this.doneTerrain.clear();
                this.savedSent.clear();
                this.savedContent.clear();
            }
        }

        private static void readSet(DataInputStream in, LongOpenHashSet set, int count) throws IOException {
            for (int i = 0; i < count; i++) {
                set.add(in.readLong());
            }
        }

        private static void writeSet(DataOutputStream out, LongOpenHashSet set) throws IOException {
            out.writeInt(set.size());
            for (LongIterator it = set.iterator(); it.hasNext(); ) {
                out.writeLong(it.nextLong());
            }
        }

        void save() {
            if (!this.dirty) {
                return;
            }
            this.dirty = false;
            try {
                Files.createDirectories(this.file.getParent());
                Path temp = this.file.resolveSibling(this.file.getFileName() + ".tmp");
                try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                    synchronized (this.done) {
                        out.writeInt(FORMAT_SAVED_CONTENT);
                        writeSet(out, this.done);
                        writeSet(out, this.doneTerrain);
                        out.writeInt(this.savedSent.size());
                        for (Long2IntMap.Entry entry : this.savedSent.long2IntEntrySet()) {
                            out.writeLong(entry.getLongKey());
                            out.writeInt(entry.getIntValue());
                            out.writeLong(this.savedContent.get(entry.getLongKey()));
                        }
                    }
                }
                Files.move(temp, this.file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                this.dirty = true;
                LodGen.LOGGER.error("Could not save {}", this.file, e);
            }
        }
    }

    private record Recipient(LodSink sink, Progress progress, Load load) {
    }

    /**
     * How much work a player causes, for /lodgen status all: the chunks built because they needed them first, and the
     * LOD chunks they got (also ones built for someone else). Since the generation started, and per second over the
     * last minute.
     */
    private static final class Load {
        final AtomicLong built = new AtomicLong();
        final AtomicLong delivered = new AtomicLong();
        /** {time, built, delivered} at each stats interval, oldest first; scheduler thread only */
        final ArrayDeque<long[]> samples = new ArrayDeque<>();
        volatile double builtRate;
        volatile double deliveredRate;

        void update(long now) {
            this.samples.add(new long[] {now, this.built.get(), this.delivered.get()});
            while (now - this.samples.getFirst()[0] > RATE_WINDOW_MILLIS) {
                this.samples.removeFirst();
            }
            long[] oldest = this.samples.getFirst();
            long[] newest = this.samples.getLast();
            double seconds = (newest[0] - oldest[0]) / 1000.0;
            this.builtRate = seconds <= 0 ? 0 : (newest[1] - oldest[1]) / seconds;
            this.deliveredRate = seconds <= 0 ? 0 : (newest[2] - oldest[2]) / seconds;
        }
    }

    /**
     * How long the workers take for a chunk of one kind, averaged over the last thousand chunks or so. The time is
     * measured on the clock, so it includes waiting for a core while the game or other workers use them
     */
    private static final class ChunkCost {
        private double nanosPerChunk; // 0 until the first chunk of this kind

        synchronized void add(long nanos, int chunks) {
            if (chunks <= 0) {
                return;
            }
            double sample = (double) nanos / chunks;
            // A tile of 256 chunks counts about as much as 256 single chunks
            double weight = 1 - Math.exp(-chunks / 1024.0);
            this.nanosPerChunk = this.nanosPerChunk == 0 ? sample : this.nanosPerChunk + (sample - this.nanosPerChunk) * weight;
        }

        /** Seconds of one worker per chunk; 0 while nothing was measured */
        synchronized double seconds() {
            return this.nanosPerChunk / 1e9;
        }
    }

    private enum Join { ADDED, ALREADY, TOO_LATE }

    /**
     * A square of chunks to build (a single chunk without features, a tile with them), or a real chunk to read from
     * the save, and everyone it goes to
     */
    private static final class Task {
        final int minX;
        final int minZ;
        final int size;
        final boolean features;
        /** Chunks that exist as real chunks on disk: built for context, but not delivered */
        final boolean[] saved;
        /** For a real chunk: when it was saved, the version this task delivers; 0 for generated LODs */
        final int savedAt;
        private final List<Recipient> recipients = new ArrayList<>(2);
        private boolean delivering;

        Task(int minX, int minZ, int size, boolean features, boolean[] saved, int savedAt) {
            this.minX = minX;
            this.minZ = minZ;
            this.size = size;
            this.features = features;
            this.saved = saved;
            this.savedAt = savedAt;
        }

        /** Whether this player still needs the chunk at this index from this task */
        boolean neededBy(int index, Progress progress) {
            long key = this.chunkKey(index);
            return this.savedAt != 0 ? !progress.hasSaved(key, this.savedAt) : !this.saved[index] && !progress.isDone(key, this.features);
        }

        /**
         * @param chunk what was delivered; null when it could not be built
         */
        void delivered(int index, Progress progress, @Nullable LodChunk chunk) {
            this.delivered(index, progress, chunk, this.features);
        }

        /** @param features whether the chunk came with features, also for a terrain task the cache had them for */
        void delivered(int index, Progress progress, @Nullable LodChunk chunk, boolean features) {
            if (this.savedAt != 0) {
                progress.markSaved(this.chunkKey(index), this.savedAt, chunk == null ? 0 : chunk.contentHash());
            } else {
                progress.markDone(this.chunkKey(index), features);
            }
        }

        long chunkKey(int index) {
            return pack(this.minX + index / this.size, this.minZ + index % this.size);
        }

        synchronized Join add(Recipient recipient) {
            if (this.delivering) {
                return Join.TOO_LATE;
            }
            for (Recipient existing : this.recipients) {
                if (existing.progress == recipient.progress) {
                    return Join.ALREADY;
                }
            }
            this.recipients.add(recipient);
            return Join.ADDED;
        }

        synchronized List<Recipient> startDelivery() {
            this.delivering = true;
            return this.recipients;
        }
    }

    private final class Dimension {
        final ServerLevel level;
        /** Null once given up: the dimension's generator only failed, see build */
        volatile @Nullable LodChunkBuilder builder;
        /** Builds failed before any worked; only counted for generators other than the noise based one */
        final AtomicInteger failedBeforeWorking = new AtomicInteger();
        volatile boolean worked;
        final SavedChunks saved; // scheduler thread only
        final Map<Long, Task> queued = new ConcurrentHashMap<>(); // terrain only, by chunk
        final Map<Long, Task> tiles = new ConcurrentHashMap<>(); // with features, by tile
        final Map<Long, Task> real = new ConcurrentHashMap<>(); // real chunks read from the save, by chunk
        @Nullable LodSink hostSink; // scheduler thread only
        boolean hostSinkCreated;

        Dimension(ServerLevel level) {
            this.level = level;
            this.builder = LodChunkBuilder.create(level, LodGenerator.this.config.structures, LodGenerator.this.config.keepUnderground);
            Path worldRoot = LodGenerator.this.server.getWorldPath(LevelResource.ROOT);
            this.saved = new SavedChunks(DimensionType.getStorageFolder(level.dimension(), worldRoot).resolve("region"));
            if (!this.builder.noiseBased()) {
                LodGen.LOGGER.info("{}: trying generator {}, not the usual noise based one", level.dimension().identifier(),
                        this.builder.generatorName());
            }
        }

        @Nullable LodSink hostSink() {
            if (!this.hostSinkCreated) {
                this.hostSinkCreated = true;
                this.hostSink = VoxySink.create(this.level);
            }
            return this.hostSink;
        }
    }

    private final MinecraftServer server;
    private final LodConfig config;
    private final boolean benchmark;
    /** Voxy runs in this game instance, so the host gets LODs without the network */
    private final boolean localVoxy;
    private final ThreadPoolExecutor workers;
    private final Thread scheduler;
    /** When the last chunk was handed to the workers; the horizon waits until there is nothing left for a while */
    private volatile long lastQueued = System.currentTimeMillis();
    /** Rough LODs beyond the radius, if horizonRadius asks for them */
    private final @Nullable LodHorizon horizon;
    /** Finds structures for the 3D map where no LOD was generated with this version */
    private final @Nullable StructureScan structureScan;
    private final Map<ResourceKey<Level>, Dimension> dimensions = new ConcurrentHashMap<>();
    private final Map<UUID, Map<ResourceKey<Level>, Progress>> progress = new ConcurrentHashMap<>();
    private final Map<UUID, Load> loads = new ConcurrentHashMap<>();
    /** Players who paused their own LODs with /lodgen pause */
    private final Set<UUID> pausedPlayers = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong generated = new AtomicLong();
    // What the LOD chunks built so far are: only terrain, with features, or read from real chunks in the save
    private final AtomicLong builtTerrain = new AtomicLong();
    private final AtomicLong builtFeatures = new AtomicLong();
    private final AtomicLong builtSaved = new AtomicLong();
    /** LODs not built but read from the cache, with or without features */
    private final AtomicLong builtCached = new AtomicLong();
    /** Worker time per chunk of the same kinds, for the time left */
    private final ChunkCost costTerrain = new ChunkCost();
    private final ChunkCost costFeatures = new ChunkCost();
    private final ChunkCost costSaved = new ChunkCost();
    private final ChunkCost costCached = new ChunkCost();
    /** Generated LODs kept for players who come later; null when it is off */
    private final @Nullable LodCache cache;
    private final AtomicLong sent = new AtomicLong();
    private final AtomicInteger errors = new AtomicInteger();
    /** Workers wake the scheduler through this as soon as they finish a chunk */
    private final Object workerFinished = new Object();
    private volatile List<Viewer> viewers = List.of();
    /** Who gets the horizon: the host, and players whose client can build it; published by the server thread */
    private volatile List<LodHorizon.Target> horizonTargets = List.of();
    private final Map<UUID, MapFocus> mapFocus = new ConcurrentHashMap<>();
    /** Last player connection that already reported its Voxy marker, so a client cannot spam resets */
    private final Map<UUID, Object> markerConnections = new ConcurrentHashMap<>();
    /** When each player last asked for the 3D map's progress view, and when they last got it (scheduler thread only) */
    private final Map<UUID, Long> progressAsked = new ConcurrentHashMap<>();
    private final Map<UUID, Long> progressSent = new HashMap<>();
    /** Which structures each player with the 3D map open was sent, in the dimension they were in; scheduler thread only */
    private final Map<UUID, SentStructures> sentStructures = new HashMap<>();
    private volatile boolean running = true;
    private volatile boolean paused;
    /** The server's ticks take longer than tickTimeLimit: only one worker runs until they are fast again */
    private volatile boolean throttled;
    /** ProtoChunk share of the unified thread budget (0 during the brief L4 panorama-first burst) */
    private volatile int protoThreadBudget = 1;
    private volatile double rate;
    private int turn; // scheduler thread only
    /** The players fillQueue takes turns between, with their progress, so a new task can go to all of them; scheduler thread only */
    private List<Viewer> activeViewers = List.of();
    private Map<Viewer, Progress> activeProgress = Map.of();

    /**
     * @param benchmark generate around the world spawn without a player and discard the result, to measure speed
     */
    LodGenerator(MinecraftServer server, LodConfig config, boolean benchmark) {
        this.server = server;
        this.config = config;
        this.benchmark = benchmark;
        this.localVoxy = !server.isDedicatedServer() && FabricLoader.getInstance().isModLoaded("voxy");
        AtomicInteger threadNumber = new AtomicInteger();
        this.workers = new ThreadPoolExecutor(config.workerThreads(), config.workerThreads(), 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new LodWorkerThread(runnable, "LodGen-Worker-" + threadNumber.incrementAndGet());
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        // Only on a dedicated server: there players come and go, in single player the host's Voxy keeps everything
        this.cache = !benchmark && server.isDedicatedServer() && config.cacheSize > 0 ? LodCache.open(server, config, config.cacheSize) : null;
        if (this.cache != null) {
            LodGen.LOGGER.info("Keeping generated LODs for later players, up to {} MB ({} MB now)", config.cacheSize,
                    this.cache.bytes() / (1024 * 1024));
        }
        this.scheduler = new Thread(this::schedulerLoop, "LodGen-Scheduler");
        this.scheduler.setDaemon(true);
        this.scheduler.start();
        LodGen.LOGGER.info("Generating LODs up to {} chunks away with {} threads ({})", config.radius, config.workerThreads(), config.performance);
        if (config.limitsPlayers()) {
            LodGen.LOGGER.info("Players without full reach (operators, or lodgen.fullreach) get LODs up to {} chunks away, the 3D map up to {}", config.radiusFor(false),
                    config.mapRadiusFor(false));
        }
        // Fast coarse horizon fills the distant terrain immediately (and previews inside radius while real LODs build)
        this.horizon = !benchmark && config.horizonRadius > 0 ? new LodHorizon(this, config) : null;
        this.structureScan = config.structures && config.mapStructures ? new StructureScan(this, config) : null;
    }

    /** Null when the horizon is off */
    @Nullable LodHorizon horizon() {
        return this.horizon;
    }

    List<LodHorizon.Target> horizonTargets() {
        return this.horizonTargets;
    }

    /** Where a player who gets LODs is */
    record Spot(ServerLevel level, int chunkX, int chunkZ) {
    }

    List<Spot> playerSpots() {
        List<Spot> spots = new ArrayList<>();
        for (Viewer viewer : this.viewers) {
            spots.add(new Spot(viewer.level, viewer.chunkX, viewer.chunkZ));
        }
        return spots;
    }

    /** Whether this player already got a real LOD of the chunk in their dimension (generated or read from the save) */
    boolean hasReal(LodHorizon.Target target, long key) {
        Viewer viewer = this.viewerOf(target.id());
        if (viewer == null || viewer.level != target.level()) {
            return false;
        }
        Progress progress = this.progressOf(viewer);
        return progress.isDone(key, false) || progress.hasSaved(key, 1);
    }

    /** Whether Voxy runs in this game instance */
    boolean localVoxy() {
        return this.localVoxy;
    }

    boolean isThrottled() {
        return this.throttled;
    }

    /**
     * Whether the generation has nothing left to do: nothing is being built, and no chunk was handed out for a few
     * seconds. The horizon only comes after the real LODs; moving on starts new rings, and the horizon waits again.
     * The rings shown in /lodgen are no good for this: they start again now and then to look for changed real chunks.
     */
    boolean idle() {
        return this.inFlight.get() == 0 && System.currentTimeMillis() - this.lastQueued > IDLE_MILLIS;
    }

    static long pack(int x, int z) {
        return (long) x & 0xFFFFFFFFL | ((long) z & 0xFFFFFFFFL) << 32;
    }

    /** Server thread: publish who gets LODs and where they are */
    void onServerTick() {
        List<Viewer> current = new ArrayList<>();
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            boolean host = this.localVoxy && this.server.isSingleplayerOwner(player.nameAndId());
            if (!host && !(this.config.sendToPlayers && ServerPlayNetworking.canSend(player, LodChunkPayload.TYPE))) {
                continue;
            }
            ChunkPos pos = player.chunkPosition();
            // The chunks the game sends this player itself
            int viewDistance = Mth.clamp(player.requestedViewDistance(), 2, this.server.getPlayerList().getViewDistance());
            boolean fullReach = host || LodPermissions.has(player, LodPermissions.FULL_REACH);
            current.add(new Viewer(player.getUUID(), player.getScoreboardName(), host, (ServerLevel) player.level(), pos.x(), pos.z(), player.getYRot(),
                    viewDistance, player, 0, 0, 0, fullReach, this.config.radiusFor(fullReach), this.config.mapRadiusFor(fullReach)));
        }
        if (current.isEmpty() && this.benchmark) {
            current.add(new Viewer(NO_PLAYER, "benchmark", false, this.server.overworld(), 0, 0, 0, 0, null, 0, 0, 0, true, this.config.radius,
                    this.config.mapRadius));
        }
        this.viewers = List.copyOf(current);
        if (this.horizon != null) {
            List<LodHorizon.Target> targets = new ArrayList<>();
            for (Viewer viewer : current) {
                if (viewer.host || viewer.player != null && ServerPlayNetworking.canSend(viewer.player, LodCoarseHorizonPayload.TYPE)) {
                    if (!this.pausedPlayers.contains(viewer.id)) {
                        targets.add(horizonTarget(viewer));
                    }
                }
            }
            this.horizonTargets = List.copyOf(targets);
        }
    }

    private static LodHorizon.Target horizonTarget(Viewer viewer) {
        return new LodHorizon.Target(viewer.id, viewer.host, viewer.level, viewer.chunkX, viewer.chunkZ, viewer.player, viewer.radius);
    }

    /** Where a player's 3D map looks, no further from them than the server allows, and how far around it the map shows */
    record Focus(int chunkX, int chunkZ, int radius) {
    }

    /** Any thread: where the player's 3D map looks in the dimension the horizon is for, null while it is closed */
    @Nullable Focus mapFocus(LodHorizon.Target target) {
        if (!this.mapFocus.containsKey(target.id())) {
            return null;
        }
        Viewer viewer = this.viewerOf(target.id());
        if (viewer == null || viewer.level != target.level()) {
            return null;
        }
        viewer = this.withFocus(viewer, System.currentTimeMillis());
        return viewer.focusRadius <= 0 ? null : new Focus(viewer.focusX, viewer.focusZ, viewer.focusRadius);
    }

    /**
     * Whether a chunk without real LOD is left to the horizon: it has trees, and terrain alone would only take them
     * away until the details come. Where the cache has the details, those are sent right away
     *
     * @param onMap around where the 3D map looks; the horizon goes there as well, however far away it is
     */
    private boolean leftToHorizon(Viewer viewer, Progress progress, int chunkX, int chunkZ, boolean onMap) {
        if (!progress.horizon) {
            return false;
        }
        long dx = chunkX - progress.centerX;
        long dz = chunkZ - progress.centerZ;
        return (onMap || dx * dx + dz * dz <= (long) this.config.horizonRadius * this.config.horizonRadius)
                && (this.cache == null || !this.cache.has(viewer.level.dimension(), chunkX, chunkZ, true));
    }

    /** Whether the walk for the terrain only sends real chunks and what the cache has, as the horizon covers all of it */
    private boolean noTerrain(Viewer viewer, Progress progress) {
        return progress.horizon && this.config.horizonRadius >= viewer.radius;
    }

    /** Whether this player gets the horizon */
    private boolean getsHorizon(Viewer viewer) {
        return this.horizon != null
                && (viewer.host || viewer.player != null && ServerPlayNetworking.canSend(viewer.player, LodCoarseHorizonPayload.TYPE));
    }

    /**
     * The viewer with where their 3D map looks, if it is open. Not done on the server tick: the map pauses a single
     * player game, which stops the ticks but still takes in what the client sends.
     */
    private Viewer withFocus(Viewer viewer, long now) {
        MapFocus focus = this.mapFocus.get(viewer.id);
        if (focus == null || viewer.mapRadius <= 0 || focus.dimension != viewer.level.dimension() || now - focus.time >= FOCUS_TIMEOUT_MILLIS) {
            return viewer;
        }
        // Not further from the player than the server allows (in long so extreme coordinates cannot overflow int)
        long dx = (long) focus.chunkX - viewer.chunkX;
        long dz = (long) focus.chunkZ - viewer.chunkZ;
        long maxDelta = Math.max(Math.abs(dx), Math.abs(dz));
        double scale = maxDelta <= viewer.mapRadius ? 1.0 : (double) viewer.mapRadius / maxDelta;
        return new Viewer(viewer.id, viewer.name, viewer.host, viewer.level, viewer.chunkX, viewer.chunkZ, viewer.yaw, viewer.viewDistance,
                viewer.player, viewer.chunkX + (int) Math.round(dx * scale), viewer.chunkZ + (int) Math.round(dz * scale), focus.radius,
                viewer.fullReach, viewer.radius, viewer.mapRadius);
    }

    /**
     * Server thread, once a second: everyone with the 3D map open learns where the other players in their dimension
     * are, also those beyond the LODs. Not while the game is paused, but then nobody else is there anyway.
     */
    void sendMapPlayers() {
        if (this.mapFocus.isEmpty() || !this.config.farPlayers) {
            return;
        }
        long now = System.currentTimeMillis();
        this.mapFocus.values().removeIf(focus -> now - focus.time >= FOCUS_TIMEOUT_MILLIS);
        if (this.mapFocus.isEmpty()) {
            return;
        }
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            MapFocus focus = this.mapFocus.get(player.getUUID());
            // Clients of older versions only know the list without where the players look
            boolean withFacing = ServerPlayNetworking.canSend(player, MapPlayersPayload.TYPE_FACING);
            if (focus == null || now - focus.time >= FOCUS_TIMEOUT_MILLIS || !withFacing && !ServerPlayNetworking.canSend(player, MapPlayersPayload.TYPE)) {
                continue;
            }
            List<MapPlayersPayload.Entry> others = new ArrayList<>();
            for (ServerPlayer other : ((ServerLevel) player.level()).players()) {
                if (other != player && !other.isSpectator()) {
                    others.add(new MapPlayersPayload.Entry(other.getUUID(), other.getScoreboardName(), other.getX(), other.getY(), other.getZ(),
                            other.getYHeadRot()));
                }
            }
            ServerPlayNetworking.send(player, new MapPlayersPayload(player.level().dimension(), others, withFacing));
        }
    }

    /**
     * Scheduler thread, once a second: everyone with the 3D map open gets the structures around where it looks that
     * they did not get yet. Not on the server tick, as the map pauses a single player game.
     */
    private void sendMapStructures(long now) {
        if (!this.config.mapStructures || this.mapFocus.isEmpty()) {
            return;
        }
        this.mapFocus.values().removeIf(focus -> now - focus.time >= FOCUS_TIMEOUT_MILLIS);
        if (this.mapFocus.isEmpty()) {
            return;
        }
        // Who left forgets them, so they get all again when they come back
        Set<UUID> present = new HashSet<>();
        this.viewers.forEach(viewer -> present.add(viewer.id));
        this.sentStructures.keySet().retainAll(present);
        for (Viewer viewer : this.viewers) {
            MapFocus focus = this.mapFocus.get(viewer.id);
            ServerPlayer player = viewer.player;
            if (player == null || focus == null || focus.dimension != viewer.level.dimension() || now - focus.time >= FOCUS_TIMEOUT_MILLIS
                    || !ServerPlayNetworking.canSend(player, MapStructuresPayload.TYPE)) {
                continue;
            }
            SentStructures sent = this.sentStructures.get(viewer.id);
            int version = StructureMarkers.tooCommonVersion(viewer.level);
            boolean reset = sent == null || sent.dimension != focus.dimension || sent.version != version;
            if (reset) {
                sent = new SentStructures(focus.dimension, version, new LongOpenHashSet());
                this.sentStructures.put(viewer.id, sent);
            }
            // As far as LODs or the map reach from the player, those nearest to where the map looks first
            int limit = Math.max(Math.max(viewer.radius, this.config.horizonRadius), viewer.mapRadius);
            List<StructureMarkers.Marker> markers = StructureMarkers.unsent(viewer.level, viewer.chunkX, viewer.chunkZ, limit,
                    focus.chunkX, focus.chunkZ, sent.chunks, MAX_STRUCTURES_PER_SECOND, BorderBounds.of(viewer.level, this.config));
            if (reset || !markers.isEmpty()) {
                ServerPlayNetworking.send(player, new MapStructuresPayload(focus.dimension, reset, markers));
            }
        }
    }

    /** Network: the player's 3D map shows the progress view */
    void requestProgress(ServerPlayer player) {
        this.progressAsked.put(player.getUUID(), System.currentTimeMillis());
    }

    /**
     * Scheduler thread: the progress view of everyone who asked for it lately, every few seconds. A square around the
     * player as far as their LODs and horizon reach, at most PROGRESS_CELLS cells a side; a cell larger than one chunk
     * shows what most of the chunks it samples have.
     */
    private void sendMapProgress(long now) {
        if (this.progressAsked.isEmpty()) {
            return;
        }
        this.progressAsked.values().removeIf(asked -> now - asked > PROGRESS_ASK_TIMEOUT_MILLIS);
        this.progressSent.keySet().retainAll(this.progressAsked.keySet());
        for (Viewer viewer : this.viewers) {
            ServerPlayer player = viewer.player;
            if (player == null || !this.progressAsked.containsKey(viewer.id) || now - this.progressSent.getOrDefault(viewer.id, 0L) < PROGRESS_INTERVAL_MILLIS
                    || !ServerPlayNetworking.canSend(player, MapProgressPayload.TYPE)) {
                continue;
            }
            this.progressSent.put(viewer.id, now);
            int reach = Math.min(MAX_PROGRESS_RADIUS, Math.max(viewer.radius, this.horizon != null ? this.config.horizonRadius : 0));
            int side = 2 * reach + 1;
            int cell = Math.max(1, (side + PROGRESS_CELLS - 1) / PROGRESS_CELLS);
            int size = (side + cell - 1) / cell;
            int minX = viewer.chunkX - reach;
            int minZ = viewer.chunkZ - reach;
            Progress progress = this.progressOf(viewer);
            LodHorizon.Target target = this.horizon == null ? null : horizonTarget(viewer);
            byte[] cells = new byte[size * size];
            int[] votes = new int[5];
            for (int row = 0; row < size; row++) {
                for (int column = 0; column < size; column++) {
                    int x = minX + column * cell;
                    int z = minZ + row * cell;
                    if (cell == 1) {
                        cells[row * size + column] = this.progressState(viewer, progress, target, x, z);
                        continue;
                    }
                    java.util.Arrays.fill(votes, 0);
                    int quarter = Math.max(1, cell / 4);
                    votes[this.progressState(viewer, progress, target, x + quarter, z + quarter)]++;
                    votes[this.progressState(viewer, progress, target, x + cell - 1 - quarter, z + quarter)]++;
                    votes[this.progressState(viewer, progress, target, x + quarter, z + cell - 1 - quarter)]++;
                    votes[this.progressState(viewer, progress, target, x + cell - 1 - quarter, z + cell - 1 - quarter)]++;
                    int best = 0;
                    for (int state = 1; state < votes.length; state++) {
                        if (votes[state] >= votes[best]) {
                            best = state;
                        }
                    }
                    cells[row * size + column] = (byte) best;
                }
            }
            ServerPlayNetworking.send(player, new MapProgressPayload(viewer.level.dimension(), minX, minZ, cell, size, cells));
        }
    }

    private byte progressState(Viewer viewer, Progress progress, LodHorizon.@Nullable Target target, int x, int z) {
        long key = pack(x, z);
        // What the game shows itself counts as real chunks, like the explored ones sent from the save
        if (progress.hasSaved(key, 1) || viewer.viewDistance > 0 && ChunkTrackingView.isWithinDistance(viewer.chunkX, viewer.chunkZ, viewer.viewDistance, x, z, false)) {
            return MapProgressPayload.STATE_EXPLORED;
        }
        if (progress.isDone(key, true)) {
            return MapProgressPayload.STATE_DETAILS;
        }
        if (progress.isDone(key, false)) {
            return MapProgressPayload.STATE_TERRAIN;
        }
        return target != null && this.horizon.isDone(target, key) ? MapProgressPayload.STATE_HORIZON : MapProgressPayload.STATE_NONE;
    }

    /** Network: where the 3D map of the player looks now, or that it was closed */
    void setMapFocus(ServerPlayer player, MapFocusPayload payload) {
        if (payload.radius() <= 0) {
            this.mapFocus.remove(player.getUUID());
        } else {
            this.mapFocus.put(player.getUUID(), new MapFocus(player.level().dimension(), payload.chunkX(), payload.chunkZ(),
                    Math.min(payload.radius(), MAX_FOCUS_RADIUS), System.currentTimeMillis()));
        }
    }

    boolean isPaused() {
        return this.paused;
    }

    /** Applies a changed performance setting right away, without restarting the generator */
    void applyPerformance(LodConfig updated) {
        this.config.performance = updated.performance;
        this.config.threads = updated.threads;
        this.config.threadsWhilePaused = updated.threadsWhilePaused;
        this.adjustThreads();
        LodGen.LOGGER.info("Performance set to {} ({} threads)", updated.performance, updated.workerThreads());
    }

    void setPaused(boolean paused) {
        this.paused = paused;
    }

    boolean isPaused(UUID player) {
        return this.pausedPlayers.contains(player);
    }

    /** Pauses or resumes this player's own LODs; false if they get no LODs */
    boolean setPaused(ServerPlayer player, boolean paused) {
        if (this.viewerOf(player.getUUID()) == null) {
            return false;
        }
        if (paused) {
            this.pausedPlayers.add(player.getUUID());
        } else {
            this.pausedPlayers.remove(player.getUUID());
        }
        return true;
    }

    /** Server thread: a player left the server; flush dirty progress and drop per-player state from memory */
    void onPlayerDisconnect(UUID id) {
        this.markerConnections.remove(id);
        this.mapFocus.remove(id);
        this.progressAsked.remove(id);
        this.loads.remove(id);
        this.viewers = this.viewers.stream().filter(v -> !v.id.equals(id)).toList();
        this.horizonTargets = this.horizonTargets.stream().filter(t -> !t.id().equals(id)).toList();
        Map<ResourceKey<Level>, Progress> byDim = this.progress.remove(id);
        LodHorizon h = this.horizon;
        if ((byDim != null && !byDim.isEmpty()) || h != null) {
            List<Progress> toSave = byDim == null ? List.of() : List.copyOf(byDim.values());
            Thread thread = new LodWorkerThread(() -> {
                toSave.forEach(Progress::save);
                if (h != null) {
                    h.onPlayerDisconnect(id);
                }
            }, "LodGen-Disconnect-" + id.toString().substring(0, 8));
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Server thread: a dynamic dimension unloaded; drop its caches and builders */
    void onWorldUnload(ResourceKey<Level> dimension) {
        this.dimensions.remove(dimension);
        this.viewers = this.viewers.stream().filter(v -> !v.level.dimension().equals(dimension)).toList();
        this.horizonTargets = this.horizonTargets.stream().filter(t -> !t.level().dimension().equals(dimension)).toList();
        List<Progress> toSave = new ArrayList<>();
        for (Map<ResourceKey<Level>, Progress> byDim : this.progress.values()) {
            Progress p = byDim.remove(dimension);
            if (p != null) {
                toSave.add(p);
            }
        }
        LodHorizon h = this.horizon;
        if (this.structureScan != null) {
            this.structureScan.onWorldUnload(dimension);
        }
        if (!toSave.isEmpty() || h != null) {
            Thread thread = new LodWorkerThread(() -> {
                toSave.forEach(Progress::save);
                if (h != null) {
                    h.onWorldUnload(dimension);
                }
            }, "LodGen-Unload-" + dimension.identifier().getPath());
            thread.setDaemon(true);
            thread.start();
        }
    }

    /**
     * What the client found with Voxy's data for this server (see {@link VoxyMarkerPayload}). A missing or other
     * marker means Voxy's data was deleted or is new: everything is sent again. Players who never got a marker (the
     * first time with this version) only get one, so an update does not send everything to everyone again.
     * Accepted at most once per connection and handled off the server thread so a client cannot stall ticks or spam resets.
     */
    void voxyMarker(ServerPlayer player, long found) {
        UUID id = player.getUUID();
        Object connection = player.connection;
        if (this.markerConnections.put(id, connection) == connection) {
            return;
        }
        String name = player.getScoreboardName();
        boolean host = this.localVoxy && this.server.isSingleplayerOwner(player.nameAndId());
        List<ResourceKey<Level>> levelKeys = List.copyOf(this.server.levelKeys());
        Path worldRoot = this.server.getWorldPath(LevelResource.ROOT);
        Thread thread = new LodWorkerThread(() -> this.handleVoxyMarker(player, id, name, connection, host, found, levelKeys, worldRoot),
                "LodGen-Marker-" + name);
        thread.setDaemon(true);
        thread.start();
    }

    private void handleVoxyMarker(ServerPlayer player, UUID id, String name, Object connection, boolean host, long found,
            List<ResourceKey<Level>> levelKeys, Path worldRoot) {
        if (!this.running) {
            return;
        }
        Path file = worldRoot.resolve("lodgen").resolve("players").resolve(id.toString()).resolve("voxy-marker.txt");
        long marker = 0;
        try {
            if (Files.exists(file)) {
                marker = Long.parseUnsignedLong(Files.readString(file, StandardCharsets.UTF_8).trim(), 16);
            }
        } catch (IOException | NumberFormatException e) {
            LodGen.LOGGER.warn("Could not read {}: {}", file, e.toString());
        }
        boolean reset = false;
        if (marker == 0) {
            do {
                marker = new SecureRandom().nextLong();
            } while (marker == 0);
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, Long.toHexString(marker), StandardCharsets.UTF_8);
            } catch (IOException e) {
                LodGen.LOGGER.warn("Could not write {}: {}", file, e.toString());
                return;
            }
        } else if (found != marker) {
            this.resetAll(id, host, levelKeys, worldRoot);
            reset = true;
            LodGen.LOGGER.info("{} has no Voxy data from this server (new or deleted): sending all their LODs again", name);
        }
        if (found != marker && this.running) {
            long finalMarker = marker;
            boolean notifyReset = reset;
            this.server.execute(() -> {
                if (player.connection != connection || player.hasDisconnected()) {
                    return;
                }
                if (notifyReset) {
                    player.sendSystemMessage(LodChat.tag()
                            .append(LodChat.label("Your Voxy data for this server is new: all your LODs are sent again")));
                }
                if (ServerPlayNetworking.canSend(player, VoxyMarkerPayload.TYPE)) {
                    ServerPlayNetworking.send(player, new VoxyMarkerPayload(finalMarker));
                }
            });
        }
    }

    /** Forgets which LODs and horizon this player got, in every dimension, so all of it is sent again */
    private void resetAll(UUID id, boolean host, List<ResourceKey<Level>> levelKeys, Path worldRoot) {
        Map<ResourceKey<Level>, Progress> loaded = this.progress.getOrDefault(id, Map.of());
        Path lodgen = worldRoot.resolve("lodgen");
        for (ResourceKey<Level> key : levelKeys) {
            Progress progress = loaded.get(key);
            if (progress != null) {
                progress.clear();
                continue;
            }
            // Not loaded: the files go, also the host's from before other players got LODs
            Identifier name = key.identifier();
            String fileName = name.getPath() + ".bin";
            try {
                Files.deleteIfExists(lodgen.resolve("players").resolve(id.toString()).resolve(name.getNamespace()).resolve(fileName));
                if (host) {
                    Files.deleteIfExists(lodgen.resolve(name.getNamespace()).resolve(fileName));
                }
            } catch (IOException e) {
                LodGen.LOGGER.warn("Could not reset the LODs of {} in {}: {}", id, name, e.toString());
            }
        }
        // The scheduler may have loaded a dimension from its file meanwhile
        this.progress.getOrDefault(id, Map.of()).values().forEach(Progress::clear);
        if (this.horizon != null) {
            this.horizon.clearAll(this.server, id, host);
        }
    }

    /** Forgets which LODs this player already got in their current dimension, so they are sent again */
    boolean reset(ServerPlayer player) {
        Viewer viewer = this.viewerOf(player.getUUID());
        if (viewer == null) {
            return false;
        }
        this.progressOf(viewer).clear();
        if (this.getsHorizon(viewer)) {
            this.horizon.clear(horizonTarget(viewer));
        }
        return true;
    }

    String status(@Nullable ServerPlayer asking) {
        List<Viewer> current = this.viewers;
        Viewer viewer = this.statusViewer(asking, current);
        boolean viewerPaused = viewer != null && this.pausedPlayers.contains(viewer.id);
        StringBuilder text = new StringBuilder(this.paused || viewerPaused ? "[paused] " : this.throttled ? "[throttled, the server is busy] " : "");
        text.append(String.format("%.1f chunks/s, %d in progress, %d threads, %d player(s), %d sent over the network",
                this.rate, this.inFlight.get(), this.threads(), current.size(), this.sent.get()));
        text.append(String.format("; built since the start: %d (%d terrain only, %d with features, %d from the save, %d from the cache)",
                this.generated.get(), this.builtTerrain.get(), this.builtFeatures.get(), this.builtSaved.get(), this.builtCached.get()));
        if (viewer != null) {
            Dimension dimension = this.dimensions.get(viewer.level.dimension());
            if (dimension != null && dimension.builder == null) {
                text.append("; ").append(viewer.level.dimension().identifier()).append(" is not supported");
            } else {
                Progress progress = this.progressOf(viewer);
                String rings = ringStatus(progress.terrain.shownRing, viewer.radius);
                if (this.config.terrainFirst) {
                    rings = (this.noTerrain(viewer, progress) ? "details " : "terrain " + rings + ", details ") + ringStatus(progress.details.shownRing, this.featureRadius(viewer));
                }
                if (viewer.focusRadius > 0) {
                    rings += ", map at " + viewer.focusX * 16 + ", " + viewer.focusZ * 16 + " " + ringStatus(this.mapRing(viewer, progress), viewer.focusRadius);
                }
                if (this.getsHorizon(viewer)) {
                    LodHorizon.Status horizon = this.horizon.status(horizonTarget(viewer));
                    String stage = horizon.lvl() > 0 ? "L" + horizon.lvl() + " " : "";
                    rings += ", horizon " + stage + ringStatus(horizon.ring(), horizon.toRing()) + " (" + horizon.done() + " LODs, "
                            + String.format("%.0f/s", horizon.rate()) + (horizon.waiting() != null ? ", waits: " + horizon.waiting() : "") + ")";
                }
                text.append(String.format("; %s in %s: %s, %d LOD chunks, time left: %s", viewer.name, viewer.level.dimension().identifier(),
                        rings, progress.doneCount(), timeLeft(progress.secondsLeft)));
            }
        } else if (asking != null) {
            text.append("; you get no LODs (this mod or Voxy is missing on your client)");
        }
        return text.toString();
    }

    /** Short, for the F3 screen; called on the render thread */
    String debugLine() {
        boolean hostPaused = false;
        for (Viewer viewer : this.viewers) {
            if (viewer.host && this.pausedPlayers.contains(viewer.id)) {
                hostPaused = true;
                break;
            }
        }
        String state = this.paused || hostPaused ? ", paused" : this.throttled ? ", slowed down (busy server)" : "";
        return String.format(Locale.ROOT, "LOD Gen: %.1f chunks/s, %d threads (%s)%s, %d built", this.rate, this.threads(),
                this.config.performance.name().toLowerCase(Locale.ROOT), state, this.generated.get());
    }

    /** The same as {@link #status}, laid out over several lines with colours, for the /lodgen command */
    Component statusMessage(@Nullable ServerPlayer asking) {
        List<Viewer> current = this.viewers;
        Viewer viewer = this.statusViewer(asking, current);
        boolean viewerPaused = viewer != null && this.pausedPlayers.contains(viewer.id);
        MutableComponent text = LodChat.tag().append(Component.literal("Status").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD));
        if (this.paused) {
            text.append(Component.literal(current.size() > 1 ? "  paused for everyone" : "  paused").withStyle(ChatFormatting.YELLOW));
        } else if (viewerPaused) {
            text.append(Component.literal("  paused").withStyle(ChatFormatting.YELLOW));
        } else if (this.throttled) {
            text.append(Component.literal(String.format("  slowed down: ticks take %.0f ms", this.server.getAverageTickTimeNanos() / 1e6))
                    .withStyle(ChatFormatting.YELLOW));
        }
        text.append(LodChat.newLine()).append(LodChat.label("Speed  "))
                .append(LodChat.value(String.format("%.1f", this.rate))).append(LodChat.label(" chunks/s"))
                .append(LodChat.separator()).append(LodChat.value(this.inFlight.get())).append(LodChat.label(" in progress"))
                .append(LodChat.separator()).append(LodChat.value(this.threads())).append(LodChat.label(" threads"));
        text.append(LodChat.newLine()).append(LodChat.label("Players  ")).append(LodChat.value(current.size()))
                .append(LodChat.separator()).append(LodChat.value(this.sent.get())).append(LodChat.label(" sent over the network"));
        text.append(LodChat.newLine()).append(LodChat.label("Built  ")).append(LodChat.value(this.generated.get()))
                .append(LodChat.label(" (")).append(LodChat.value(this.builtTerrain.get())).append(LodChat.label(" terrain only"))
                .append(LodChat.separator()).append(LodChat.value(this.builtFeatures.get())).append(LodChat.label(" with features"))
                .append(LodChat.separator()).append(LodChat.value(this.builtSaved.get())).append(LodChat.label(" from the save"))
                .append(LodChat.separator()).append(LodChat.value(this.builtCached.get())).append(LodChat.label(" from the cache)"));
        if (this.cache != null) {
            text.append(LodChat.newLine()).append(LodChat.label("Cache  ")).append(LodChat.value(this.cache.bytes() / (1024 * 1024)))
                    .append(LodChat.label(" of " + this.cache.maxBytes() / (1024 * 1024) + " MB"));
        }
        if (viewer != null) {
            text.append(LodChat.newLine()).append(Component.literal(viewer.name).withStyle(ChatFormatting.AQUA))
                    .append(LodChat.label(" in ")).append(LodChat.value(viewer.level.dimension().identifier().toString()));
            if (viewer.radius < this.config.radius || viewer.mapRadius < this.config.mapRadius) {
                text.append(LodChat.newLine()).append(LodChat.label("  Limited, without the permission for full reach: "))
                        .append(LodChat.value(viewer.radius)).append(LodChat.label(" chunks"));
                if (viewer.mapRadius < this.config.mapRadius) {
                    text.append(LodChat.separator()).append(LodChat.label("3D map ")).append(LodChat.value(viewer.mapRadius));
                }
            }
            Dimension dimension = this.dimensions.get(viewer.level.dimension());
            if (dimension != null && dimension.builder == null) {
                text.append(LodChat.newLine()).append(Component.literal("  This dimension is not supported").withStyle(ChatFormatting.RED));
            } else {
                Progress progress = this.progressOf(viewer);
                if (!this.config.terrainFirst || !this.noTerrain(viewer, progress)) {
                    text.append(LodChat.newLine()).append(LodChat.label(this.config.terrainFirst ? "  Terrain  " : "  Rings  "))
                            .append(LodChat.progress(progress.terrain.shownRing, viewer.radius));
                }
                if (this.config.terrainFirst) {
                    text.append(LodChat.newLine()).append(LodChat.label("  Details  "))
                            .append(LodChat.progress(progress.details.shownRing, this.featureRadius(viewer)));
                }
                if (viewer.focusRadius > 0) {
                    text.append(LodChat.newLine()).append(LodChat.label("  3D map  "))
                            .append(LodChat.progress(this.mapRing(viewer, progress), viewer.focusRadius))
                            .append(LodChat.label(" at ")).append(LodChat.value(viewer.focusX * 16 + ", " + viewer.focusZ * 16));
                }
                if (this.getsHorizon(viewer)) {
                    LodHorizon.Status horizon = this.horizon.status(horizonTarget(viewer));
                    String waiting = viewerPaused ? "paused" : horizon.waiting();
                    String label = horizon.lvl() > 0 ? "  Horizon L" + horizon.lvl() + "  " : "  Horizon  ";
                    text.append(LodChat.newLine()).append(LodChat.label(label)).append(LodChat.progress(horizon.ring(), horizon.toRing()));
                    if (waiting != null) {
                        text.append(Component.literal("  waits: " + waiting).withStyle(ChatFormatting.YELLOW));
                    } else if (horizon.ring() <= horizon.toRing()) {
                        text.append(LodChat.separator()).append(LodChat.value(String.format("%.0f", horizon.rate()))).append(LodChat.label(" chunks/s"));
                    }
                }
                text.append(LodChat.newLine()).append(LodChat.label("  LOD chunks  ")).append(LodChat.value(progress.doneCount()));
                if (this.getsHorizon(viewer)) {
                    text.append(LodChat.separator()).append(LodChat.value(this.horizon.status(horizonTarget(viewer)).done())).append(LodChat.label(" horizon"));
                }
                text.append(LodChat.newLine()).append(LodChat.label("  Time left  ")).append(LodChat.value(timeLeft(progress.secondsLeft)));
            }
        } else if (asking != null) {
            text.append(LodChat.newLine()).append(Component.literal("You get no LODs: this mod or Voxy is missing on your client")
                    .withStyle(ChatFormatting.YELLOW));
        }
        return text;
    }

    /**
     * For /lodgen status all: every player on the server, with how far they get LODs, how far along they are and how
     * much work they cause, so admins see who loads the server
     */
    Component statusAllMessage() {
        long now = System.currentTimeMillis();
        Map<UUID, Viewer> byId = new HashMap<>();
        for (Viewer viewer : this.viewers) {
            byId.put(viewer.id, this.withFocus(viewer, now));
        }
        List<ServerPlayer> players = this.server.getPlayerList().getPlayers();
        int getting = 0;
        for (ServerPlayer player : players) {
            if (byId.containsKey(player.getUUID())) {
                getting++;
            }
        }
        MutableComponent text = LodChat.tag().append(Component.literal("All players").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                .append(LodChat.label("  " + getting + " of " + players.size() + " get LODs"))
                .append(LodChat.separator()).append(LodChat.value(String.format(Locale.ROOT, "%.1f", this.rate))).append(LodChat.label(" chunks/s in all"));
        if (this.config.limitsPlayers()) {
            text.append(LodChat.newLine()).append(LodChat.label("Without full reach: ")).append(LodChat.value(this.config.radiusFor(false)))
                    .append(LodChat.label(" chunks")).append(LodChat.separator()).append(LodChat.label("3D map "))
                    .append(LodChat.value(this.config.mapRadiusFor(false)));
        }
        long total = 0;
        for (Load load : this.loads.values()) {
            total += load.built.get();
        }
        for (ServerPlayer player : players) {
            Viewer viewer = byId.get(player.getUUID());
            text.append(LodChat.newLine()).append(Component.literal(player.getScoreboardName()).withStyle(ChatFormatting.AQUA));
            if (viewer == null) {
                text.append(LodChat.label("  no LODs (this mod or Voxy missing)"));
                continue;
            }
            text.append(Component.literal(viewer.host ? "  host" : viewer.fullReach && this.config.limitsPlayers() ? "  full reach" : "").withStyle(ChatFormatting.GOLD));
            text.append(LodChat.label("  " + viewer.level.dimension().identifier().getPath()));
            if (this.pausedPlayers.contains(viewer.id)) {
                text.append(Component.literal("  paused").withStyle(ChatFormatting.YELLOW));
            }
            Load load = this.loads.get(viewer.id);
            long built = load == null ? 0 : load.built.get();
            text.append(LodChat.newLine()).append(LodChat.label("  Built for them  ")).append(LodChat.value(built))
                    .append(LodChat.label(String.format(Locale.ROOT, " (%.1f/s, %d%%)", load == null ? 0 : load.builtRate,
                            total == 0 ? 0 : Math.round(100.0 * built / total))))
                    .append(LodChat.separator()).append(LodChat.label("got ")).append(LodChat.value(load == null ? 0 : load.delivered.get()))
                    .append(LodChat.label(String.format(Locale.ROOT, " (%.1f/s)", load == null ? 0 : load.deliveredRate)));
            Dimension dimension = this.dimensions.get(viewer.level.dimension());
            if (dimension != null && dimension.builder == null) {
                text.append(LodChat.newLine()).append(Component.literal("  This dimension is not supported").withStyle(ChatFormatting.RED));
                continue;
            }
            Progress progress = this.progressOf(viewer);
            boolean details = this.config.terrainFirst && this.noTerrain(viewer, progress);
            text.append(LodChat.newLine()).append(LodChat.label(details ? "  Details  " : "  Terrain  "))
                    .append(details ? LodChat.progress(progress.details.shownRing, this.featureRadius(viewer)) : LodChat.progress(progress.terrain.shownRing, viewer.radius))
                    .append(LodChat.separator()).append(LodChat.label("time left ")).append(LodChat.value(timeLeft(progress.secondsLeft)));
            if (viewer.focusRadius > 0) {
                text.append(LodChat.label("  3D map open at ")).append(LodChat.value(viewer.focusX * 16 + ", " + viewer.focusZ * 16));
            }
            if (this.getsHorizon(viewer)) {
                text.append(LodChat.separator()).append(LodChat.value(this.horizon.status(horizonTarget(viewer)).done())).append(LodChat.label(" horizon"));
            }
        }
        return text;
    }

    /** How far the LODs around where the 3D map looks are: the horizon builds them if the player gets it */
    private int mapRing(Viewer viewer, Progress progress) {
        return progress.horizon ? this.horizon.mapStatus(horizonTarget(viewer), viewer.focusRadius).ring() : progress.focus.shownRing;
    }

    /** Whose progress the status shows: the asking player's, or the only player's when the console asks */
    private @Nullable Viewer statusViewer(@Nullable ServerPlayer asking, List<Viewer> current) {
        Viewer viewer = asking == null ? null : this.viewerOf(asking.getUUID());
        if (viewer == null && current.size() == 1) {
            viewer = current.getFirst();
        }
        return viewer == null ? null : this.withFocus(viewer, System.currentTimeMillis());
    }

    void stop() {
        this.running = false;
        if (this.horizon != null) {
            this.horizon.stop();
        }
        if (this.structureScan != null) {
            this.structureScan.stop();
        }
        this.scheduler.interrupt();
        this.workers.shutdown();
        try {
            if (!this.workers.awaitTermination(10, TimeUnit.SECONDS)) {
                this.workers.shutdownNow();
            }
            this.scheduler.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        this.saveAll();
        if (this.cache != null) {
            this.cache.close();
        }
    }

    private @Nullable Viewer viewerOf(UUID id) {
        for (Viewer viewer : this.viewers) {
            if (viewer.id.equals(id)) {
                return viewer;
            }
        }
        return null;
    }

    private Progress progressOf(Viewer viewer) {
        ResourceKey<Level> key = viewer.level.dimension();
        return this.progress.computeIfAbsent(viewer.id, id -> new ConcurrentHashMap<>()).computeIfAbsent(key, k -> {
            Path lodgen = this.server.getWorldPath(LevelResource.ROOT).resolve("lodgen");
            String fileName = key.identifier().getPath() + ".bin";
            Path file = lodgen.resolve("players").resolve(viewer.id.toString()).resolve(key.identifier().getNamespace()).resolve(fileName);
            // Before LODs were sent to other players, the host's progress was stored directly in lodgen/
            Path legacy = viewer.host ? lodgen.resolve(key.identifier().getNamespace()).resolve(fileName) : null;
            return new Progress(file, legacy);
        });
    }

    private void saveAll() {
        for (Map<ResourceKey<Level>, Progress> byDimension : this.progress.values()) {
            byDimension.values().forEach(Progress::save);
        }
    }

    private void schedulerLoop() {
        long lastSave = System.currentTimeMillis();
        long lastStats = lastSave;
        long generatedAtLastStats = 0;
        // {time, chunks generated by then}, oldest first
        ArrayDeque<long[]> samples = new ArrayDeque<>();
        samples.add(new long[] {lastSave, 0});
        long lastStructures = 0;
        long lastEstimate = 0;
        while (this.running) {
            try {
                boolean full = false;
                this.updateThrottle();
                this.adjustThreads();
                if (!this.paused && this.protoThreadBudget > 0) {
                    full = this.fillQueue();
                }

                long now = System.currentTimeMillis();
                if (now - lastStats >= STATS_INTERVAL_MILLIS) {
                    long total = this.generated.get();
                    samples.add(new long[] {now, total});
                    while (now - samples.getFirst()[0] > RATE_WINDOW_MILLIS) {
                        samples.removeFirst();
                    }
                    long[] oldest = samples.getFirst();
                    this.rate = now == oldest[0] ? 0 : (total - oldest[1]) * 1000.0 / (now - oldest[0]);
                    for (Load load : this.loads.values()) {
                        load.update(now);
                    }
                    if (total != generatedAtLastStats) {
                        LodGen.LOGGER.info("{}", this.status(null));
                    }
                    generatedAtLastStats = total;
                    lastStats = now;
                }
                if (now - lastEstimate >= ESTIMATE_INTERVAL_MILLIS) {
                    this.estimateTimeLeft();
                    lastEstimate = now;
                }
                if (now - lastStructures >= STRUCTURES_INTERVAL_MILLIS) {
                    this.sendMapProgress(now);
                    this.sendMapStructures(now);
                    lastStructures = now;
                }
                if (now - lastSave >= SAVE_INTERVAL_MILLIS) {
                    this.saveAll();
                    if (this.cache != null) {
                        this.cache.trim();
                    }
                    lastSave = now;
                    if (this.config.sendSavedChunks) {
                        // Real chunks change when players build: walk again to send the ones saved since
                        this.progress.values().forEach(byDimension -> byDimension.values().forEach(progress -> progress.rescan = true));
                    }
                }

                if (full) {
                    // The workers have enough to do: continue as soon as one of them is done
                    synchronized (this.workerFinished) {
                        if (this.inFlight.get() >= this.capacity()) {
                            this.workerFinished.wait(50);
                        }
                    }
                } else {
                    // Nothing left, or players are waiting for their send rate
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LodGen.LOGGER.error("LOD scheduler failed", e);
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    /**
     * Takes turns between the players, one chunk each, until the workers have enough to do.
     *
     * @return whether the queue is full
     */
    private boolean fillQueue() {
        List<Viewer> current = this.viewers;
        long now = System.currentTimeMillis();
        List<Viewer> active = new ArrayList<>(current.size());
        Map<Viewer, Progress> progresses = new HashMap<>();
        for (Viewer published : current) {
            Viewer viewer = this.withFocus(published, now);
            Dimension dimension = this.dimensions.computeIfAbsent(viewer.level.dimension(), key -> new Dimension(viewer.level));
            Progress progress = this.progressOf(viewer);
            if (dimension.builder == null || this.pausedPlayers.contains(viewer.id) || now < progress.pausedUntil) {
                continue;
            }
            this.refillTokens(viewer, progress, now);
            active.add(viewer);
            progresses.put(viewer, progress);
        }
        this.activeViewers = active;
        this.activeProgress = progresses;

        // Workers usually free one slot at a time: start with a different player each time, or the first one in the
        // list would take every free slot
        int start = active.isEmpty() ? 0 : Math.floorMod(this.turn++, active.size());
        int capacity = this.capacity();
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            for (int i = 0; i < active.size(); i++) {
                if (this.inFlight.get() >= capacity) {
                    return true;
                }
                Viewer viewer = active.get((start + i) % active.size());
                if (this.queueNext(viewer, progresses.get(viewer))) {
                    progressed = true;
                }
            }
        }
        return this.inFlight.get() >= capacity;
    }

    private int capacity() {
        return this.protoThreadBudget * 2;
    }

    /** Details reach no further than the player's LODs themselves, also when featureRadius is set larger than radius */
    private int featureRadius(Viewer viewer) {
        return Math.min(this.config.featureRadius, viewer.radius);
    }

    // Total shared worker thread budget across ProtoChunks and Fast-Horizon
    private int threads() {
        if (this.server.isPaused()) {
            return this.config.workerThreadsWhilePaused();
        }
        return this.throttled ? 1 : this.config.workerThreads();
    }

    /**
     * Slows down to one worker while the server's ticks (averaged over the last 5 seconds) take longer than
     * tickTimeLimit, and speeds up again once they are well below it, so it does not flip back and forth. A paused
     * game does not tick.
     */
    private void updateThrottle() {
        int limit = this.config.tickTimeLimit;
        if (limit <= 0 || this.server.isPaused()) {
            this.throttled = false;
            return;
        }
        double millis = this.server.getAverageTickTimeNanos() / 1e6;
        if (millis > limit && !this.throttled) {
            this.throttled = true;
            LodGen.LOGGER.info("Ticks take {} ms, more than {} ms: slowing down to one thread", Math.round(millis), limit);
        } else if (millis < limit * 0.75 && this.throttled) {
            this.throttled = false;
            LodGen.LOGGER.info("Ticks take {} ms again: back to {} threads", Math.round(millis), this.config.workerThreads());
        }
    }

    private void adjustThreads() {
        int total = Math.max(1, this.threads());
        int horizonBudget = 0;
        int protoBudget = total;
        if (!this.paused && this.horizon != null) {
            if (this.horizon.needsPanorama()) {
                // Panorama-first: give all configured threads to the host's horizon for a few seconds so terrain fills immediately
                horizonBudget = total;
                protoBudget = 0;
            } else if (this.horizon.hasWork()) {
                if (this.idle()) {
                    horizonBudget = total;
                    protoBudget = 1; // keep pool ready; no ProtoChunk work queued
                } else if (total >= 2) {
                    int div = this.horizon.needsRemotePanorama(true) ? 2 : this.horizon.needsNearDetail() && total >= 6 ? 3 : 4;
                    horizonBudget = Math.max(1, total / div);
                    protoBudget = total - horizonBudget;
                } else if (this.horizon.needsRemotePanorama(true)) {
                    // A single thread takes turns: while the player's limit is used up, it builds LODs
                    horizonBudget = 1;
                    protoBudget = 0;
                }
            }
        }
        this.protoThreadBudget = protoBudget;
        if (this.horizon != null) {
            this.horizon.setThreadBudget(horizonBudget);
        }
        int poolWanted = Math.max(1, protoBudget);
        if (poolWanted > this.workers.getMaximumPoolSize()) {
            this.workers.setMaximumPoolSize(poolWanted);
            this.workers.setCorePoolSize(poolWanted);
        } else if (poolWanted < this.workers.getMaximumPoolSize()) {
            // Extra workers finish their chunk, then stop
            this.workers.setCorePoolSize(poolWanted);
            this.workers.setMaximumPoolSize(poolWanted);
        }
    }

    // The host gets LODs without the network; everyone else is limited to protect their connection
    private void refillTokens(Viewer viewer, Progress progress, long now) {
        if (viewer.host || viewer.player == null) {
            progress.tokens = Double.MAX_VALUE;
            return;
        }
        double limit = this.config.maxChunksPerSecondPerPlayer;
        if (progress.lastRefill == 0 || progress.tokens > limit) {
            progress.tokens = limit;
        } else {
            progress.tokens = Math.min(limit, progress.tokens + (now - progress.lastRefill) * limit / 1000.0);
        }
        progress.lastRefill = now;
    }

    /**
     * Hands a new task also to the other players in the same dimension who need it. Their walks start where they look
     * and go round the other way, so they seldom reach a chunk while it is still being built for someone else: two
     * players close to each other would cause most chunks to be built twice
     */
    private void shareTask(Viewer builtFor, Dimension dimension, Task task, int chunkX, int chunkZ) {
        for (Viewer other : this.activeViewers) {
            if (other.id.equals(builtFor.id) || other.level != builtFor.level) {
                continue;
            }
            Progress progress = this.activeProgress.get(other);
            if (progress == null || progress.tokens < 1 || progress.terrain.ring < 0) {
                continue;
            }
            long dx = chunkX - progress.centerX;
            long dz = chunkZ - progress.centerZ;
            long limit = task.features ? this.featureRadius(other) : other.radius;
            if (dx * dx + dz * dz > limit * limit || progress.viewDistance > 0
                    && ChunkTrackingView.isWithinDistance(progress.centerX, progress.centerZ, progress.viewDistance, chunkX, chunkZ, false)) {
                continue;
            }
            if (!task.features && task.savedAt == 0 && this.leftToHorizon(other, progress, chunkX, chunkZ, false)) {
                continue;
            }
            int wanted = this.wanted(task, progress);
            if (wanted == 0) {
                continue;
            }
            LodSink sink = other.host ? dimension.hostSink()
                    : other.player == null ? LodSink.DISCARD : new NetworkSink(other.player, other.level.dimension());
            if (sink == null) {
                continue;
            }
            Load load = this.loads.computeIfAbsent(other.id, id -> new Load());
            if (task.add(new Recipient(sink, progress, load)) == Join.ADDED) {
                progress.tokens -= wanted;
            }
        }
    }

    /**
     * Estimates for each player how long until their terrain and details reach the radius: the chunks still to come
     * times what such chunks took lately, shared among the workers and the other players who need work. Players
     * close to each other share most chunks (see {@link #shareTask}), so they count less. Not the 3D map or the
     * horizon. Players who get LODs over the network take at least as long as their send rate allows
     */
    private void estimateTimeLeft() {
        Map<Viewer, Progress> progresses = new HashMap<>();
        Map<Viewer, long[]> work = new HashMap<>();
        for (Viewer viewer : this.viewers) {
            Progress progress = this.progressOf(viewer);
            progresses.put(viewer, progress);
            long[] left = this.workLeft(viewer, progress);
            if (left == null) {
                progress.secondsLeft = -1;
            } else {
                work.put(viewer, left);
            }
        }
        double terrain = this.costTerrain.seconds();
        double features = this.costFeatures.seconds();
        // Reading a real chunk costs about as much as building terrain; until one was read, that is close enough
        double saved = this.costSaved.seconds() > 0 ? this.costSaved.seconds() : terrain;
        // Until something came from the cache: reading one takes a few milliseconds
        double cached = this.costCached.seconds() > 0 ? this.costCached.seconds() : 0.005;
        for (Map.Entry<Viewer, long[]> entry : work.entrySet()) {
            Viewer viewer = entry.getKey();
            long[] left = entry.getValue();
            Progress progress = progresses.get(viewer);
            long chunks = left[0] + left[1] + left[2] + left[3];
            if (chunks == 0) {
                progress.secondsLeft = 0;
                continue;
            }
            if (left[0] > 0 && terrain == 0 || left[1] > 0 && features == 0 || left[2] > 0 && saved == 0) {
                // Nothing of that kind built yet: no idea how long it takes here
                progress.secondsLeft = -1;
                continue;
            }
            // Every other player who needs work takes a share of the workers, less the closer they are
            double sharing = 1;
            for (Map.Entry<Viewer, long[]> other : work.entrySet()) {
                Viewer otherViewer = other.getKey();
                long[] otherLeft = other.getValue();
                if (otherViewer == viewer || otherLeft[0] + otherLeft[1] + otherLeft[2] + otherLeft[3] == 0) {
                    continue;
                }
                if (otherViewer.level != viewer.level) {
                    sharing += 1;
                } else {
                    Progress otherProgress = progresses.get(otherViewer);
                    double distance = Math.hypot(otherProgress.centerX - progress.centerX, otherProgress.centerZ - progress.centerZ);
                    sharing += Math.clamp(distance / (2.0 * Math.max(1, viewer.radius)), 0, 1);
                }
            }
            double seconds = (left[0] * terrain + left[1] * features + left[2] * saved + left[3] * cached) * sharing / Math.max(1, this.threads());
            if (!viewer.host) {
                seconds = Math.max(seconds, (double) chunks / this.config.maxChunksPerSecondPerPlayer);
            }
            progress.secondsLeft = seconds;
        }
    }

    /**
     * The chunks a player still needs up to the radius: {terrain only, with features, real ones from the save, in the
     * cache}. Only
     * the rings their walks have not passed yet count. With a large radius only a grid of samples is looked at.
     *
     * @return null if their walk has not started or their dimension gets no LODs
     */
    private long @Nullable [] workLeft(Viewer viewer, Progress progress) {
        Dimension dimension = this.dimensions.get(viewer.level.dimension());
        if (dimension == null || dimension.builder == null || progress.terrain.ring < 0) {
            return null;
        }
        long[] left = new long[4];
        LodCache cache = this.cache;
        ResourceKey<Level> key = viewer.level.dimension();
        int radius = viewer.radius;
        int featureRadius = this.featureRadius(viewer);
        boolean terrainFirst = this.config.terrainFirst;
        int terrainFrom = progress.terrain.ring;
        int detailsFrom = progress.details.ring;
        if (terrainFrom > radius && (!terrainFirst || detailsFrom > featureRadius)) {
            return left;
        }
        double positions = (2.0 * radius + 1) * (2.0 * radius + 1);
        int step = (int) Math.max(1, Math.ceil(Math.sqrt(positions / MAX_ESTIMATE_SAMPLES)));
        long weight = (long) step * step;
        long radiusSquared = (long) radius * radius;
        long featureSquared = (long) featureRadius * featureRadius;
        BorderBounds border = progress.border;
        for (int dx = -radius; dx <= radius; dx += step) {
            for (int dz = -radius; dz <= radius; dz += step) {
                long distanceSquared = (long) dx * dx + (long) dz * dz;
                if (distanceSquared > radiusSquared) {
                    continue;
                }
                int ring = Math.max(Math.abs(dx), Math.abs(dz));
                boolean terrain = ring >= terrainFrom;
                boolean details = terrainFirst ? ring >= detailsFrom && distanceSquared <= featureSquared : terrain && ring <= featureRadius;
                if (!terrain && !details) {
                    continue;
                }
                int chunkX = progress.centerX + dx;
                int chunkZ = progress.centerZ + dz;
                if (!border.contains(chunkX, chunkZ) || progress.viewDistance > 0
                        && ChunkTrackingView.isWithinDistance(progress.centerX, progress.centerZ, progress.viewDistance, chunkX, chunkZ, false)) {
                    continue;
                }
                long chunkKey = pack(chunkX, chunkZ);
                int savedAt = dimension.saved.savedAt(chunkX, chunkZ);
                if (savedAt != 0) {
                    if (terrain && this.config.sendSavedChunks && !progress.hasSaved(chunkKey, savedAt)) {
                        left[2] += weight;
                    }
                    continue;
                }
                boolean cachedDetails = cache != null && cache.has(key, chunkX, chunkZ, true);
                boolean cachedTerrain = cachedDetails || cache != null && cache.has(key, chunkX, chunkZ, false);
                if (terrainFirst) {
                    // First the terrain, later the details replace it: both are work. If the cache has the details,
                    // the terrain step brings them already
                    boolean terrainNeeded = terrain && !progress.isDone(chunkKey, false) && !this.leftToHorizon(viewer, progress, chunkX, chunkZ, false);
                    if (terrainNeeded) {
                        left[cachedTerrain ? 3 : 0] += weight;
                    }
                    if (details && !progress.isDone(chunkKey, true) && !(cachedDetails && terrainNeeded)) {
                        left[cachedDetails ? 3 : 1] += weight;
                    }
                } else if (details) {
                    if (!progress.isDone(chunkKey, true)) {
                        left[cachedDetails ? 3 : 1] += weight;
                    }
                } else if (!progress.isDone(chunkKey, false) && !this.leftToHorizon(viewer, progress, chunkX, chunkZ, false)) {
                    left[cachedTerrain ? 3 : 0] += weight;
                }
            }
        }
        return left;
    }

    /** Like "about 1 h 20 min", for the status */
    static String timeLeft(double seconds) {
        if (seconds < 0) {
            return "estimating";
        }
        if (seconds == 0) {
            return "done";
        }
        long minutes = Math.round(seconds / 60);
        if (minutes < 1) {
            return "less than a minute";
        }
        if (minutes < 60) {
            return "about " + minutes + " min";
        }
        // Rounded to 5 minutes above an hour and to 30 above ten hours: the estimate is not that exact
        long rounded = minutes < 600 ? Math.round(minutes / 5.0) * 5 : Math.round(minutes / 30.0) * 30;
        long hours = rounded / 60;
        long rest = rounded % 60;
        return "about " + hours + " h" + (rest == 0 ? "" : " " + rest + " min");
    }

    private static String ringStatus(int ring, int limit) {
        return ring < 0 ? "starting" : ring > limit ? "done" : "ring " + ring + "/" + limit;
    }

    /** The position on a square ring (see {@link #queueNext}) in the direction of the given yaw */
    private static int ringIndexToward(float yaw, int ring) {
        double radians = Math.toRadians(yaw);
        double x = -Math.sin(radians);
        double z = Math.cos(radians);
        double scale = ring / Math.max(Math.abs(x), Math.abs(z));
        int dx = Math.clamp(Math.round(x * scale), -ring, ring);
        int dz = Math.clamp(Math.round(z * scale), -ring, ring);
        if (dz == -ring && dx < ring) {
            return dx + ring; // side 0
        } else if (dx == ring && dz < ring) {
            return 2 * ring + dz + ring; // side 1
        } else if (dz == ring && dx > -ring) {
            return 4 * ring + ring - dx; // side 2
        }
        return 6 * ring + ring - dz; // side 3
    }

    /**
     * Decides what a player gets next. In a single pass, the rings around them carry details up to featureRadius and
     * terrain beyond. With terrainFirst, terrain covers everything quickly first and the details follow: the terrain
     * stays twice as far ahead, so close details do not wait for the whole radius.
     *
     * @return whether a chunk was queued for them
     */
    private boolean queueNext(Viewer viewer, Progress progress) {
        if (progress.tokens < 1) {
            return false;
        }
        int viewDistance = viewer.viewDistance == 0 ? 0 : viewer.viewDistance + this.config.viewDistanceMargin;
        // The game loads a circle: the first ring that reaches beyond it is the one through its diagonal
        int minRing = Math.max(1, (int) (viewDistance / Math.sqrt(2)));
        BorderBounds border = BorderBounds.of(viewer.level, this.config);
        boolean borderGrew = !progress.border.covers(border);
        boolean horizon = this.getsHorizon(viewer) && this.horizon.available(horizonTarget(viewer));
        if (progress.horizon != horizon) {
            // The walks may have left terrain to the horizon that has to be built now, or the other way round
            progress.horizon = horizon;
            progress.rescan = true;
        }
        progress.border = border;
        if (progress.terrain.ring < 0 || progress.rescan || borderGrew || progress.viewDistance != viewDistance
                || Math.max(Math.abs(viewer.chunkX - progress.centerX), Math.abs(viewer.chunkZ - progress.centerZ)) >= RESCAN_DISTANCE) {
            progress.centerX = viewer.chunkX;
            progress.centerZ = viewer.chunkZ;
            progress.viewDistance = viewDistance;
            progress.terrain.start(minRing, viewer.yaw);
            progress.details.start(minRing, viewer.yaw);
            progress.focus.ring = -1;
            progress.rescan = false;
        }
        if (viewer.focusRadius > 0) {
            // The 3D map is open: first the terrain around where it looks, nearest first
            if (progress.focus.ring < 0 || progress.focusRadius != viewer.focusRadius
                    || Math.max(Math.abs(viewer.focusX - progress.focusX), Math.abs(viewer.focusZ - progress.focusZ)) >= FOCUS_MOVE) {
                progress.focusX = viewer.focusX;
                progress.focusZ = viewer.focusZ;
                progress.focusRadius = viewer.focusRadius;
                progress.focus.start(0, viewer.yaw);
            }
            if (progress.focus.ring <= progress.focusRadius) {
                if (this.walk(viewer, progress, progress.focus, progress.focusX, progress.focusZ, progress.focusRadius, false)) {
                    return true;
                }
                if (progress.focus.ring <= progress.focusRadius) {
                    return false;
                }
            }
        } else {
            progress.focus.ring = -1;
            progress.focus.shownRing = -1;
        }
        if (!this.config.terrainFirst) {
            return this.walk(viewer, progress, progress.terrain, progress.centerX, progress.centerZ, viewer.radius, false);
        }
        while (true) {
            boolean terrainDone = progress.terrain.ring > viewer.radius;
            boolean detailsDone = progress.details.ring > this.featureRadius(viewer);
            if (terrainDone && detailsDone) {
                return false;
            }
            boolean details = terrainDone || !detailsDone && 2 * progress.details.ring <= progress.terrain.ring;
            Cursor cursor = details ? progress.details : progress.terrain;
            int limit = details ? this.featureRadius(viewer) : viewer.radius;
            if (this.walk(viewer, progress, cursor, progress.centerX, progress.centerZ, limit, details)) {
                return true;
            }
            if (cursor.ring <= limit) {
                // Waiting (send rate, Voxy not ready, a tile being delivered): try again later
                return false;
            }
        }
    }

    /**
     * Walks square rings around the player (or where their 3D map looks), nearest first and starting where they look,
     * to the next chunk they still need.
     *
     * @param onlyDetails every chunk on this walk gets details; otherwise only up to featureRadius in a single pass
     * @return whether a chunk was queued for them
     */
    private boolean walk(Viewer viewer, Progress progress, Cursor cursor, int centerX, int centerZ, int limit, boolean onlyDetails) {
        Dimension dimension = this.dimensions.get(viewer.level.dimension());
        long radiusSquared = (long) limit * limit;
        BorderBounds border = progress.border;
        long reach = border.reach(centerX, centerZ);
        while (cursor.ring <= limit) {
            int ring = cursor.ring;
            if (ring > reach) {
                // Only chunks beyond the world border are left: the walk is done
                cursor.shownRing = limit;
                cursor.ring = limit + 1;
                break;
            }
            int index = cursor.ringIndex;
            cursor.shownRing = ring;
            // Ring 0 is the center chunk alone
            int ringSize = Math.max(1, 8 * ring);
            if (index >= ringSize) {
                cursor.start(cursor.ring + 1, viewer.yaw);
                continue;
            }
            cursor.ringIndex++;
            int dx = 0;
            int dz = 0;
            if (ring > 0) {
                // From where the player looks, alternately one step further to each side
                int step = (index + 1) / 2;
                index = Math.floorMod(cursor.ringStart + (index % 2 == 1 ? step : -step), ringSize);
                int side = index / (2 * ring);
                int offset = index % (2 * ring);
                switch (side) {
                    case 0 -> { dx = -ring + offset; dz = -ring; }
                    case 1 -> { dx = ring; dz = -ring + offset; }
                    case 2 -> { dx = ring - offset; dz = ring; }
                    default -> { dx = -ring; dz = ring - offset; }
                }
            }
            int chunkX = centerX + dx;
            int chunkZ = centerZ + dz;
            if ((long) dx * dx + (long) dz * dz > radiusSquared || !border.contains(chunkX, chunkZ) || progress.viewDistance > 0
                    && ChunkTrackingView.isWithinDistance(progress.centerX, progress.centerZ, progress.viewDistance, chunkX, chunkZ, false)) {
                // Beyond the radius or the world border, or a chunk the game shows itself
                continue;
            }
            long key = pack(chunkX, chunkZ);
            // Around the 3D map only terrain: it is about seeing far quickly, the details follow near the player
            boolean features = onlyDetails || cursor != progress.focus && !this.config.terrainFirst && ring <= this.featureRadius(viewer);
            int savedAt = dimension.saved.savedAt(chunkX, chunkZ);
            if (savedAt != 0) {
                // A real chunk: its LOD comes from the save, with the players' builds, never from generated terrain.
                // Sent once per version, by the walk that covers the whole radius
                if (!this.config.sendSavedChunks || cursor == progress.details || progress.hasSaved(key, savedAt)) {
                    continue;
                }
                features = false;
            } else if (progress.isDone(key, features) || !features && this.leftToHorizon(viewer, progress, chunkX, chunkZ, cursor == progress.focus)) {
                continue;
            }

            LodSink sink = viewer.host ? dimension.hostSink()
                    : viewer.player == null ? LodSink.DISCARD : new NetworkSink(viewer.player, viewer.level.dimension());
            if (sink == null) {
                cursor.ringIndex--;
                return false;
            }
            Load load = this.loads.computeIfAbsent(viewer.id, id -> new Load());
            Recipient recipient = new Recipient(sink, progress, load);

            // Features are built in tiles, terrain and real chunks chunk by chunk
            int size = features ? this.config.tileSize : 1;
            int minX = Math.floorDiv(chunkX, size) * size;
            int minZ = Math.floorDiv(chunkZ, size) * size;
            Map<Long, Task> tasks = savedAt != 0 ? dimension.real : features ? dimension.tiles : dimension.queued;
            long taskKey = pack(minX, minZ);

            // Already being built for someone else: add this player to it
            Task task = tasks.get(taskKey);
            if (task == null) {
                boolean[] saved = new boolean[size * size];
                if (savedAt == 0 && size > 1) {
                    for (int i = 0; i < saved.length; i++) {
                        saved[i] = dimension.saved.exists(minX + i / size, minZ + i % size);
                    }
                }
                task = new Task(minX, minZ, size, features, saved, savedAt);
                task.add(recipient);
                tasks.put(taskKey, task);
                load.built.addAndGet((long) size * size);
                progress.tokens -= this.wanted(task, progress);
                this.shareTask(viewer, dimension, task, chunkX, chunkZ);
                this.inFlight.incrementAndGet();
                this.lastQueued = System.currentTimeMillis();
                Task queued = task;
                this.workers.execute(() -> this.build(dimension, queued, taskKey));
                return true;
            }
            switch (task.add(recipient)) {
                case ADDED -> {
                    progress.tokens -= this.wanted(task, progress);
                    return true;
                }
                case ALREADY -> {
                    // Another chunk of a tile this player already waits for
                }
                case TOO_LATE -> {
                    // Look at it again once that delivery is over
                    cursor.ringIndex--;
                    return false;
                }
            }
        }
        cursor.shownRing = cursor.ring;
        return false;
    }

    /** How many chunks of the task the player will get, for their send rate */
    private int wanted(Task task, Progress progress) {
        int count = 0;
        for (int index = 0; index < task.saved.length; index++) {
            if (task.neededBy(index, progress)) {
                count++;
            }
        }
        return count;
    }

    private void build(Dimension dimension, Task task, long taskKey) {
        try {
            if (!this.running) {
                return;
            }
            List<LodChunk> chunks = null;
            LodChunkBuilder builder = dimension.builder;
            long started = System.nanoTime();
            // A terrain task the cache has with features delivers those: the player needs no details there later
            boolean features = task.features;
            boolean built = false;
            try {
                if (builder == null) {
                    // Given up on this dimension while the task waited
                } else if (task.savedAt != 0) {
                    LodChunk chunk = builder.fromSaved(new ChunkPos(task.minX, task.minZ));
                    chunks = chunk == null ? null : List.of(chunk);
                } else if ((chunks = this.fromCache(dimension, task)) != null) {
                    LodChunk first = chunks.isEmpty() ? null : chunks.getFirst();
                    features = task.features || first != null && first.cachedWithFeatures;
                    // A tile's real chunks are not in it
                    int read = 0;
                    for (LodChunk chunk : chunks) {
                        read += chunk == null ? 0 : 1;
                    }
                    this.generated.addAndGet(read);
                    this.builtCached.addAndGet(read);
                    this.costCached.add(System.nanoTime() - started, read);
                } else {
                    chunks = task.features
                            ? builder.buildTile(task.minX, task.minZ, task.size, () -> !this.running)
                            : List.of(builder.build(new ChunkPos(task.minX, task.minZ)));
                    dimension.worked = true;
                    built = true;
                }
                if (chunks != null) {
                    if (task.savedAt != 0 || built) {
                        this.generated.addAndGet(chunks.size());
                        (task.savedAt != 0 ? this.builtSaved : task.features ? this.builtFeatures : this.builtTerrain).addAndGet(chunks.size());
                        (task.savedAt != 0 ? this.costSaved : task.features ? this.costFeatures : this.costTerrain)
                                .add(System.nanoTime() - started, chunks.size());
                    }
                }
            } catch (Throwable t) {
                if (!this.running) {
                    // The world is closing (and workers get interrupted): nothing is lost, it is built next time
                    return;
                }
                if (this.errors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                    LodGen.LOGGER.error("Could not build the LOD for chunk {}, {}", task.minX, task.minZ, t);
                }
                if (task.savedAt == 0 && !builder.noiseBased() && !dimension.worked
                        && dimension.failedBeforeWorking.incrementAndGet() == MAX_FAILURES_OF_UNKNOWN_GENERATOR) {
                    dimension.builder = null;
                    LodGen.LOGGER.warn("{}: no LODs, its generator {} does not work outside the chunk system",
                            dimension.level.dimension().identifier(), builder.generatorName());
                }
            }
            if (!this.running) {
                return;
            }
            // Where the border is now, also if it moved while the task was being built
            BorderBounds border = BorderBounds.of(dimension.level, this.config);
            for (Recipient recipient : task.startDelivery()) {
                this.deliver(task, chunks, recipient, border, features);
            }
            if (built && chunks != null) {
                this.keep(dimension, task, chunks);
            }
        } finally {
            (task.savedAt != 0 ? dimension.real : task.features ? dimension.tiles : dimension.queued).remove(taskKey);
            this.inFlight.decrementAndGet();
            synchronized (this.workerFinished) {
                this.workerFinished.notify();
            }
        }
    }

    /**
     * The task's LODs from the cache: a terrain task's chunk with features if the cache has them, terrain only
     * otherwise; for a tile all its generated chunks with features, or null if one is missing (it is built anew then)
     */
    private @Nullable List<LodChunk> fromCache(Dimension dimension, Task task) {
        LodCache cache = this.cache;
        if (cache == null) {
            return null;
        }
        ResourceKey<Level> key = dimension.level.dimension();
        LodChunk[] chunks = new LodChunk[task.saved.length];
        for (int index = 0; index < chunks.length; index++) {
            int chunkX = task.minX + index / task.size;
            int chunkZ = task.minZ + index % task.size;
            if (task.saved[index]) {
                continue;
            }
            if (!cache.has(key, chunkX, chunkZ, true) && (task.features || !cache.has(key, chunkX, chunkZ, false))) {
                return null;
            }
        }
        for (int index = 0; index < chunks.length; index++) {
            if (task.saved[index]) {
                continue;
            }
            int chunkX = task.minX + index / task.size;
            int chunkZ = task.minZ + index % task.size;
            LodCache.Entry entry = cache.get(key, chunkX, chunkZ, true);
            boolean withFeatures = entry != null;
            if (entry == null && !task.features) {
                entry = cache.get(key, chunkX, chunkZ, false);
            }
            if (entry == null) {
                return null;
            }
            PalettedContainerFactory now = dimension.level.palettedContainerFactory();
            if (entry.mapping() == cache.mapping()) {
                chunks[index] = LodChunk.fromEncoded(chunkX, chunkZ, entry.data(), now, withFeatures);
            } else {
                // Written while block states or biomes were numbered differently: translated, and kept again like that
                PalettedContainerFactory from = cache.factoryFor(entry.mapping(), now);
                if (from == null) {
                    return null;
                }
                chunks[index] = LodChunk.translated(chunkX, chunkZ, entry.data(), from, now, withFeatures);
                cache.put(key, chunkX, chunkZ, withFeatures, chunks[index].encoded());
            }
        }
        return Arrays.asList(chunks);
    }

    /** Whether generated LODs are kept for later players, see {@link #pregenerate} */
    boolean caches() {
        return this.cache != null;
    }

    /** How large the cache may grow, in bytes; 0 without one */
    long cacheMaxBytes() {
        return this.cache == null ? 0 : this.cache.maxBytes();
    }

    /**
     * For /lodgen pregen: builds what the cache lacks at this tile (with features) or chunk (terrain only) and keeps
     * it there, so players get it read from disk when they come. Real chunks are left out, they come from the save.
     *
     * @param saved real chunks of the dimension, one per calling thread (they are not thread safe)
     * @return how many LODs were built; 0 when the cache had all of them or nothing can be built there
     */
    int pregenerate(ServerLevel level, SavedChunks saved, int minX, int minZ, int size, boolean features, BooleanSupplier stopped) {
        LodCache cache = this.cache;
        if (cache == null || !this.running) {
            return 0;
        }
        Dimension dimension = this.dimensions.computeIfAbsent(level.dimension(), key -> new Dimension(level));
        LodChunkBuilder builder = dimension.builder;
        if (builder == null) {
            return 0;
        }
        ResourceKey<Level> key = level.dimension();
        boolean[] savedFlags = new boolean[size * size];
        boolean missing = false;
        for (int index = 0; index < savedFlags.length; index++) {
            int chunkX = minX + index / size;
            int chunkZ = minZ + index % size;
            savedFlags[index] = saved.exists(chunkX, chunkZ);
            if (!savedFlags[index] && !cache.has(key, chunkX, chunkZ, true) && (features || !cache.has(key, chunkX, chunkZ, false))) {
                missing = true;
            }
        }
        if (!missing) {
            return 0;
        }
        long started = System.nanoTime();
        List<LodChunk> chunks = features
                ? builder.buildTile(minX, minZ, size, () -> !this.running || stopped.getAsBoolean())
                : List.of(builder.build(new ChunkPos(minX, minZ)));
        if (!this.running || stopped.getAsBoolean()) {
            return 0;
        }
        dimension.worked = true;
        this.generated.addAndGet(chunks.size());
        (features ? this.builtFeatures : this.builtTerrain).addAndGet(chunks.size());
        (features ? this.costFeatures : this.costTerrain).add(System.nanoTime() - started, chunks.size());
        this.keep(dimension, new Task(minX, minZ, size, features, savedFlags, 0), chunks);
        return chunks.size();
    }

    /** Keeps what was built for players who come later */
    private void keep(Dimension dimension, Task task, List<LodChunk> chunks) {
        LodCache cache = this.cache;
        if (cache == null) {
            return;
        }
        ResourceKey<Level> key = dimension.level.dimension();
        for (int index = 0; index < chunks.size() && index < task.saved.length; index++) {
            LodChunk chunk = chunks.get(index);
            if (!task.saved[index] && chunk != null) {
                cache.put(key, chunk.x, chunk.z, task.features, chunk.encoded());
            }
        }
    }

    private void deliver(Task task, @Nullable List<LodChunk> chunks, Recipient recipient, BorderBounds border, boolean features) {
        for (int index = 0; index < task.saved.length; index++) {
            if (!task.neededBy(index, recipient.progress)) {
                continue;
            }
            if (!border.contains(task.minX + index / task.size, task.minZ + index % task.size)) {
                // Part of a tile that reaches beyond the world border: built for its features, but not sent. Not
                // marked as done either, so it follows if the border grows
                continue;
            }
            if (chunks == null) {
                // Skip it instead of failing on it forever
                task.delivered(index, recipient.progress, null);
                continue;
            }
            LodChunk chunk = chunks.get(index);
            try {
                // The server saves loaded chunks again and again, mostly without changes: those need not be sent
                if (task.savedAt != 0 && recipient.progress.hasSavedContent(task.chunkKey(index), chunk.contentHash())) {
                    task.delivered(index, recipient.progress, chunk);
                    continue;
                }
                if (!recipient.sink.accept(chunk)) {
                    // Not ready (Voxy still loading, player left or switched dimension): try again later
                    recipient.progress.pausedUntil = System.currentTimeMillis() + RETRY_MILLIS;
                    recipient.progress.rescan = true;
                    return;
                }
                task.delivered(index, recipient.progress, chunk, features);
                recipient.load.delivered.incrementAndGet();
                if (recipient.sink instanceof NetworkSink) {
                    this.sent.incrementAndGet();
                }
            } catch (Throwable t) {
                task.delivered(index, recipient.progress, null);
                if (this.errors.incrementAndGet() <= MAX_LOGGED_ERRORS) {
                    LodGen.LOGGER.error("Could not deliver the LOD for chunk {}, {}", task.minX + index / task.size, task.minZ + index % task.size, t);
                }
            }
        }
    }
}
