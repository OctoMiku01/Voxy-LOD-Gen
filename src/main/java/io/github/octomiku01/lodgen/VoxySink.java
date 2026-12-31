package io.github.octomiku01.lodgen;

import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Hands LODs straight to Voxy in this game instance: for the player hosting a single player world, whose client runs
 * in the same process as the server. Only loaded when Voxy is installed.
 */
public final class VoxySink implements LodSink {
    private final WorldIdentifier world;
    private final ServerLevel level;

    private VoxySink(WorldIdentifier world, ServerLevel level) {
        this.world = world;
        this.level = level;
    }

    static @Nullable LodSink create(ServerLevel level) {
        WorldIdentifier world = WorldIdentifier.of(level);
        return world == null ? null : new VoxySink(world, level);
    }

    @Override
    public boolean accept(LodChunk chunk) {
        RealChunkIngest ingest = new RealChunkIngest(this.level, this.world, chunk.x, chunk.z);
        chunk.forEachSection(ingest);
        return ingest.finish();
    }
}
