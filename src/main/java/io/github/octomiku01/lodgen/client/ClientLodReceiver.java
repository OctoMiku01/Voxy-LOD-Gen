package io.github.octomiku01.lodgen.client;

import io.github.octomiku01.lodgen.LodChunk;
import io.github.octomiku01.lodgen.LodChunkPayload;
import io.github.octomiku01.lodgen.VoxyCoarseSink;
import java.util.ArrayDeque;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.jetbrains.annotations.Nullable;

/**
 * Hands LODs received from the server to Voxy. LODs that arrive before Voxy is ready (e.g. right after joining) are
 * kept and handed over later: the server counts them as delivered and would not send them again.
 * Only loaded when Voxy is installed; used on the client thread only.
 */
final class ClientLodReceiver {
    private static final int MAX_PENDING = 4096;
    private static final int RETRIES_PER_TICK = 64;

    private static final ArrayDeque<LodChunkPayload> PENDING = new ArrayDeque<>();
    private static @Nullable PalettedContainerFactory emptyAirFactory;
    private static @Nullable LevelChunkSection emptyAirSection;
    /** Handed to Voxy since joining, for the F3 screen */
    private static int received;

    private ClientLodReceiver() {
    }

    static void receive(LodChunkPayload payload, Minecraft client) {
        if (!PENDING.isEmpty() || !ingest(payload, client)) {
            if (PENDING.size() >= MAX_PENDING) {
                PENDING.pollFirst();
            }
            PENDING.addLast(payload);
        }
    }

    static void tick(Minecraft client) {
        for (int i = 0; i < RETRIES_PER_TICK && !PENDING.isEmpty(); i++) {
            if (!ingest(PENDING.peekFirst(), client)) {
                return;
            }
            PENDING.pollFirst();
        }
    }

    static void clear() {
        PENDING.clear();
        emptyAirFactory = null;
        emptyAirSection = null;
        received = 0;
    }

    static int received() {
        return received;
    }

    static int pending() {
        return PENDING.size();
    }

    private static LevelChunkSection emptyAir(PalettedContainerFactory factory) {
        if (emptyAirFactory != factory || emptyAirSection == null) {
            emptyAirFactory = factory;
            emptyAirSection = new LevelChunkSection(factory);
        }
        return emptyAirSection;
    }

    /**
     * @return false if Voxy cannot take it yet; LODs for another dimension than the current one are dropped
     */
    private static boolean ingest(LodChunkPayload payload, Minecraft client) {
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
        PalettedContainerFactory factory = level.palettedContainerFactory();
        boolean[] accepted = {true};
        int[] highestY = {Integer.MIN_VALUE};
        LodChunk.decode(payload.data(), factory, (sectionY, section, skyLight, blockLight) -> {
            if (sectionY > highestY[0]) {
                highestY[0] = sectionY;
            }
            if (accepted[0] && !VoxelIngestService.rawIngest(world, section, payload.x(), sectionY, payload.z(), blockLight, skyLight)) {
                accepted[0] = false;
            }
        });
        if (accepted[0]) {
            if (highestY[0] != Integer.MIN_VALUE) {
                VoxyCoarseSink.clearSkyAbove(world, payload.x(), payload.z(), highestY[0] + 1, level.getMaxSectionY(), emptyAir(factory));
            }
            received++;
        }
        return accepted[0];
    }
}
