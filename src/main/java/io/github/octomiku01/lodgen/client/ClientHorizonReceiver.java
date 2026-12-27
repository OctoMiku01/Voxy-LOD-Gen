package io.github.octomiku01.lodgen.client;

import io.github.octomiku01.lodgen.CoarseSink;
import io.github.octomiku01.lodgen.LodChunk;
import io.github.octomiku01.lodgen.LodCoarseHorizonPayload;
import io.github.octomiku01.lodgen.LodGen;
import io.github.octomiku01.lodgen.LodHorizonBuilder;
import io.github.octomiku01.lodgen.LodHorizonPayload;
import io.github.octomiku01.lodgen.VoxyCoarseSink;
import io.github.octomiku01.lodgen.VoxySink;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Receives horizon data from the server and writes it to Voxy on a background thread. Handles both the new coarse
 * section-level horizon ({@link LodCoarseHorizonPayload}, written directly to Voxy L1..L4 via {@link VoxyCoarseSink})
 * and legacy chunk-level samples ({@link LodHorizonPayload}) for compatibility. Only loaded when Voxy is installed.
 */
final class ClientHorizonReceiver {
    private static final int MAX_QUEUED = 200_000;
    private static final int MAX_VOXY_BACKLOG = 10_000;

    private sealed interface Work permits LegacyWork, CoarseWork {
        ClientLevel level();
    }

    private record LegacyWork(ClientLevel level, WorldIdentifier world, LodHorizonPayload.Chunk chunk) implements Work {
    }

    private record CoarseWork(ClientLevel level, int lodLevel, List<CoarseSink.Column> columns) implements Work {
    }

    private static final LinkedBlockingQueue<Work> QUEUE = new LinkedBlockingQueue<>(MAX_QUEUED);
    private static final ArrayDeque<LodHorizonPayload> PENDING_LEGACY = new ArrayDeque<>();
    private static final ArrayDeque<LodCoarseHorizonPayload> PENDING_COARSE = new ArrayDeque<>();
    private static volatile int built;
    private static @Nullable Thread thread;

    private ClientHorizonReceiver() {
    }

    // Client thread
    static void receive(LodHorizonPayload payload, Minecraft client) {
        if (!PENDING_LEGACY.isEmpty() || !queueLegacy(payload, client)) {
            PENDING_LEGACY.addLast(payload);
        }
    }

    // Client thread
    static void receiveCoarse(LodCoarseHorizonPayload payload, Minecraft client) {
        if (!PENDING_COARSE.isEmpty() || !queueCoarse(payload, client)) {
            PENDING_COARSE.addLast(payload);
        }
    }

    static void tick(Minecraft client) {
        while (!PENDING_COARSE.isEmpty() && queueCoarse(PENDING_COARSE.peekFirst(), client)) {
            PENDING_COARSE.pollFirst();
        }
        while (!PENDING_LEGACY.isEmpty() && queueLegacy(PENDING_LEGACY.peekFirst(), client)) {
            PENDING_LEGACY.pollFirst();
        }
    }

    static void clear() {
        PENDING_COARSE.clear();
        PENDING_LEGACY.clear();
        QUEUE.clear();
        built = 0;
    }

    static int built() {
        return built;
    }

    static int waiting() {
        return QUEUE.size();
    }

    private static boolean queueCoarse(LodCoarseHorizonPayload payload, Minecraft client) {
        ClientLevel level = client.level;
        if (level == null) {
            return false;
        }
        if (!level.dimension().equals(payload.dimension())) {
            return true;
        }
        if (WorldIdentifier.of(level) == null) {
            return false;
        }
        start();
        QUEUE.offer(new CoarseWork(level, payload.level(), payload.columns()));
        return true;
    }

    private static boolean queueLegacy(LodHorizonPayload payload, Minecraft client) {
        ClientLevel level = client.level;
        if (level == null) {
            return false;
        }
        if (!level.dimension().equals(payload.dimension())) {
            return true;
        }
        WorldIdentifier world = WorldIdentifier.of(level);
        if (world == null) {
            return false;
        }
        start();
        for (LodHorizonPayload.Chunk chunk : payload.chunks()) {
            if (!QUEUE.offer(new LegacyWork(level, world, chunk))) {
                break;
            }
        }
        return true;
    }

    private static synchronized void start() {
        if (thread == null) {
            thread = new Thread(ClientHorizonReceiver::run, "LodGen-Horizon-Client");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            thread.start();
        }
    }

    private static void run() {
        @Nullable ClientLevel currentLevel = null;
        @Nullable LodHorizonBuilder legacyBuilder = null;
        @Nullable VoxyCoarseSink coarseSink = null;
        try {
            while (true) {
                Work work = QUEUE.take();
                if (work.level() != Minecraft.getInstance().level) {
                    continue;
                }
                if (work.level() != currentLevel) {
                    currentLevel = work.level();
                    legacyBuilder = new LodHorizonBuilder(work.level());
                    coarseSink = VoxyCoarseSink.create(work.level());
                }
                if (work instanceof CoarseWork coarse) {
                    if (coarseSink == null) {
                        coarseSink = VoxyCoarseSink.create(coarse.level());
                    }
                    if (coarseSink == null) {
                        continue;
                    }
                    while (coarseSink.busy() && coarse.level() == Minecraft.getInstance().level) {
                        Thread.sleep(50);
                    }
                    try {
                        if (coarseSink.writeGroup(coarse.lodLevel(), coarse.columns())) {
                            built += coarse.columns().size();
                        }
                    } catch (RuntimeException e) {
                        LodGen.LOGGER.warn("Could not write coarse horizon L{}", coarse.lodLevel(), e);
                    }
                } else if (work instanceof LegacyWork legacy) {
                    while (VoxySink.backlog() > MAX_VOXY_BACKLOG) {
                        Thread.sleep(50);
                    }
                    try {
                        LodHorizonPayload.Chunk chunk = legacy.chunk();
                        LodChunk lod = legacyBuilder.build(chunk.x(), chunk.z(), chunk.samples());
                        lod.forEachSection((sectionY, section, skyLight, blockLight) ->
                                VoxelIngestService.rawIngest(legacy.world(), section, chunk.x(), sectionY, chunk.z(), blockLight, skyLight));
                        built++;
                    } catch (RuntimeException e) {
                        LodGen.LOGGER.warn("Could not build the horizon at chunk {}, {}", legacy.chunk().x(), legacy.chunk().z(), e);
                    }
                }
            }
        } catch (InterruptedException e) {
            // Daemon thread ends with the game
        }
    }
}
