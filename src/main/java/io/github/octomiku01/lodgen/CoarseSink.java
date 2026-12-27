package io.github.octomiku01.lodgen;

import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

/**
 * Accepts coarse horizon section columns (32 x 32 height/biome grids at LOD levels 1..4) without exposing any Voxy
 * types to server-only code.
 */
public interface CoarseSink {
    record Column(int sx, int sz, int[] heights, Holder<Biome>[] biomes) {
    }

    /** Whether Voxy currently has a heavy backlog and the caller should pause briefly */
    boolean busy();

    /**
     * Writes one section column (at L4) or a 2 x 2 sibling group of columns (at L1..L3) and, for L1..L3, links all
     * non-empty written sections into their parent section atomically after all siblings are written.
     *
     * @return {@code true} if written, {@code false} if Voxy is not ready yet
     */
    boolean writeGroup(int lvl, List<Column> columns);
}
