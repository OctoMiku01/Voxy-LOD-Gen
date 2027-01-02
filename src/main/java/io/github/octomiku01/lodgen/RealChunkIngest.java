package io.github.octomiku01.lodgen;

import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jetbrains.annotations.Nullable;

/**
 * Hands the sections of one real chunk to Voxy. Voxy writes them later on its own threads; from the start of this on,
 * the horizon leaves the chunk alone. The last section waits for {@link #finish}: by then it is known where the chunk
 * ends, and what the horizon guessed above it goes away together with it.
 */
public final class RealChunkIngest implements LodChunk.SectionConsumer {
    private final Level level;
    private final WorldIdentifier world;
    private final @Nullable WorldEngine engine;
    private final int x;
    private final int z;
    private boolean accepted;
    private boolean markedReal;
    private int lastY;
    private @Nullable LevelChunkSection last;
    private @Nullable DataLayer lastSky;
    private @Nullable DataLayer lastBlock;

    public RealChunkIngest(Level level, WorldIdentifier world, int x, int z) {
        this.level = level;
        this.world = world;
        this.x = x;
        this.z = z;
        this.engine = world.getOrCreateEngine();
        this.accepted = this.engine != null && this.engine.isLive();
    }

    @Override
    public void accept(int sectionY, LevelChunkSection section, @Nullable DataLayer skyLight, @Nullable DataLayer blockLight) {
        this.ingestLast();
        this.lastY = sectionY;
        this.last = section;
        this.lastSky = skyLight;
        this.lastBlock = blockLight;
    }

    /** @return false if Voxy did not take all of it */
    public boolean finish() {
        if (this.accepted && this.last != null) {
            RealChunks.of(this.engine).clearAbove(this.x, this.z, this.lastY + 1, this.level.getMaxSectionY(),
                    this.level.dimensionType().hasSkyLight() ? 15 : 0);
            this.ingestLast();
            if (!this.accepted) {
                RealChunks.of(this.engine).cancelClearAbove(this.x, this.z);
            }
        }
        return this.accepted;
    }

    private void ingestLast() {
        if (this.accepted && this.last != null) {
            this.accepted = VoxelIngestService.rawIngest(this.world, this.last, this.x, this.lastY, this.z, this.lastBlock, this.lastSky);
            if (this.accepted && !this.markedReal) {
                this.markedReal = true;
                RealChunks.of(this.engine).add(this.x, this.z);
            }
        }
    }
}
