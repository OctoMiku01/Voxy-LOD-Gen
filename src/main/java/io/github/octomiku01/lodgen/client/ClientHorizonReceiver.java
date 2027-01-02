package io.github.octomiku01.lodgen.client;

import io.github.octomiku01.lodgen.HorizonReceiptPayload;
import io.github.octomiku01.lodgen.LodCoarseHorizonPayload;
import io.github.octomiku01.lodgen.LodGen;
import io.github.octomiku01.lodgen.VoxyCoarseSink;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Receives the horizon from the server ({@link LodCoarseHorizonPayload}), writes it straight to Voxy's levels L1 to L4
 * with {@link VoxyCoarseSink} on a background thread and confirms what Voxy took ({@link HorizonReceiptPayload}).
 * Whatever is dropped here is not confirmed, so the server sends it again the next time the player comes. Only loaded
 * when Voxy is installed.
 */
final class ClientHorizonReceiver {
    private static final int MAX_QUEUED = 200_000;
    private static final int MAX_PENDING = 10_000;

    private record Work(@Nullable ClientLevel level, @Nullable LodCoarseHorizonPayload payload) {
    }

    private static final Work CLEAR_SENTINEL = new Work(null, null);

    private record Written(ClientLevel level, HorizonReceiptPayload.Entry entry) {
    }

    private static final LinkedBlockingQueue<Work> QUEUE = new LinkedBlockingQueue<>(MAX_QUEUED);
    /** What came before Voxy was ready; client thread only */
    private static final ArrayDeque<LodCoarseHorizonPayload> PENDING = new ArrayDeque<>();
    /** What Voxy took and the server does not know yet */
    private static final Queue<Written> WRITTEN = new ConcurrentLinkedQueue<>();
    private static volatile int built;
    private static @Nullable Thread thread;

    private ClientHorizonReceiver() {
    }

    // Client thread
    static void receive(LodCoarseHorizonPayload payload, Minecraft client) {
        if ((!PENDING.isEmpty() || !queue(payload, client)) && PENDING.size() < MAX_PENDING) {
            PENDING.addLast(payload);
        }
    }

    static void tick(Minecraft client) {
        while (!PENDING.isEmpty() && queue(PENDING.peekFirst(), client)) {
            PENDING.pollFirst();
        }
        confirm(client);
    }

    static void clear() {
        PENDING.clear();
        QUEUE.clear();
        WRITTEN.clear();
        built = 0;
        if (thread != null) {
            // Wake the background thread so it drops references to the disconnected ClientLevel and VoxyCoarseSink
            QUEUE.offer(CLEAR_SENTINEL);
        }
    }

    static int built() {
        return built;
    }

    static int waiting() {
        return QUEUE.size();
    }

    private static void confirm(Minecraft client) {
        if (WRITTEN.isEmpty() || client.level == null) {
            return;
        }
        List<HorizonReceiptPayload.Entry> entries = new ArrayList<>();
        while (entries.size() < HorizonReceiptPayload.MAX_ENTRIES) {
            Written written = WRITTEN.poll();
            if (written == null) {
                break;
            }
            // Written just before the player left: this may be another server already
            if (written.level() == client.level) {
                entries.add(written.entry());
            }
        }
        if (!entries.isEmpty() && ClientPlayNetworking.canSend(HorizonReceiptPayload.TYPE)) {
            ClientPlayNetworking.send(new HorizonReceiptPayload(client.level.dimension(), entries));
        }
    }

    /** @return false if Voxy cannot take it yet; sections of another dimension than the current one are dropped */
    private static boolean queue(LodCoarseHorizonPayload payload, Minecraft client) {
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
        QUEUE.offer(new Work(level, payload));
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
        @Nullable VoxyCoarseSink sink = null;
        try {
            while (true) {
                Work work = QUEUE.take();
                if (work == CLEAR_SENTINEL || work.level() == null || work.payload() == null) {
                    currentLevel = null;
                    sink = null;
                    continue;
                }
                if (work.level() != currentLevel) {
                    currentLevel = work.level();
                    sink = null;
                }
                LodCoarseHorizonPayload payload = work.payload();
                try {
                    while (work.level() == Minecraft.getInstance().level) {
                        if (sink == null) {
                            sink = VoxyCoarseSink.create(work.level());
                        }
                        if (sink != null && !sink.busy() && sink.writeGroup(payload.level(), payload.columns())) {
                            built += payload.columns().size();
                            WRITTEN.add(new Written(work.level(), HorizonReceiptPayload.Entry.of(payload.level(), payload.columns().getFirst())));
                            break;
                        }
                        Thread.sleep(50);
                    }
                } catch (RuntimeException e) {
                    LodGen.LOGGER.warn("Could not write coarse horizon L{}", payload.level(), e);
                }
            }
        } catch (InterruptedException e) {
            // Daemon thread ends with the game
        }
    }
}
