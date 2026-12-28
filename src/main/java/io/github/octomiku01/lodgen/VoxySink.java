package io.github.octomiku01.lodgen;

import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jetbrains.annotations.Nullable;

/**
 * Hands LODs straight to Voxy in this game instance: for the player hosting a single player world, whose client runs
 * in the same process as the server. Only loaded when Voxy is installed.
 */
public final class VoxySink implements LodSink {
    private final WorldIdentifier world;
    private final int maxSectionY;
    private final LevelChunkSection emptyAirSection;

    private VoxySink(WorldIdentifier world, ServerLevel level) {
        this.world = world;
        this.maxSectionY = level.getMaxSectionY();
        this.emptyAirSection = new LevelChunkSection(level.palettedContainerFactory());
    }

    /** Sections Voxy was given but has not taken in yet; they wait in memory */
    public static int backlog() {
        VoxyInstance instance = VoxyCommon.getInstance();
        return instance == null ? 0 : instance.getIngestService().getTaskCount();
    }

    static @Nullable LodSink create(ServerLevel level) {
        WorldIdentifier world = WorldIdentifier.of(level);
        return world == null ? null : new VoxySink(world, level);
    }

    @Override
    public boolean accept(LodChunk chunk) {
        boolean[] accepted = {true};
        int[] highestY = {Integer.MIN_VALUE};
        chunk.forEachSection((sectionY, section, skyLight, blockLight) -> {
            if (sectionY > highestY[0]) {
                highestY[0] = sectionY;
            }
            if (accepted[0] && !VoxelIngestService.rawIngest(this.world, section, chunk.x, sectionY, chunk.z, blockLight, skyLight)) {
                accepted[0] = false;
            }
        });
        if (accepted[0] && highestY[0] != Integer.MIN_VALUE) {
            VoxyCoarseSink.clearSkyAbove(this.world, chunk.x, chunk.z, highestY[0] + 1, this.maxSectionY, this.emptyAirSection);
        }
        return accepted[0];
    }
}
