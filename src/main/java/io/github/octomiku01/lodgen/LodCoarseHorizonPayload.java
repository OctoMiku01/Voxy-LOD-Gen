package io.github.octomiku01.lodgen;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.jetbrains.annotations.Nullable;

/**
 * Server to client: one coarse horizon section column (at L4) or a 2 x 2 sibling group (at L1..L3), each carrying a
 * 32 x 32 grid of ground heights, optional secondary heights (floating-island underside or cavern ceiling), and
 * palette-indexed biomes. One L4 column covers 1,024 chunks in ~2 KiB, letting multiplayer clients fill huge horizons
 * quickly without ever needing the world seed.
 */
public record LodCoarseHorizonPayload(ResourceKey<Level> dimension, int level, byte mode, List<CoarseSink.Column> columns) implements CustomPacketPayload {
    public static final Type<LodCoarseHorizonPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath(LodGen.MOD_ID, "coarse_horizon"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodCoarseHorizonPayload> CODEC = StreamCodec.ofMember(
            LodCoarseHorizonPayload::write, LodCoarseHorizonPayload::read);
    private static final int GRID_SIZE = 32 * 32;
    private static final int MAX_COLUMNS = 4;

    private void write(RegistryFriendlyByteBuf buf) {
        IdMap<Holder<Biome>> biomeIds = buf.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
        buf.writeResourceKey(this.dimension);
        buf.writeByte(this.level);
        buf.writeByte(this.mode);
        buf.writeByte(this.columns.size());

        // Build a compact biome palette shared across the columns in this payload
        List<Holder<Biome>> palette = new ArrayList<>();
        Object2IntOpenHashMap<Holder<Biome>> paletteIndex = new Object2IntOpenHashMap<>();
        paletteIndex.defaultReturnValue(-1);
        int[][] mappedBiomes = new int[this.columns.size()][GRID_SIZE];
        for (int c = 0; c < this.columns.size(); c++) {
            Holder<Biome>[] colBiomes = this.columns.get(c).biomes();
            int[] out = mappedBiomes[c];
            for (int i = 0; i < GRID_SIZE; i++) {
                Holder<Biome> b = colBiomes[i];
                int idx = paletteIndex.getInt(b);
                if (idx < 0) {
                    idx = palette.size();
                    palette.add(b);
                    paletteIndex.put(b, idx);
                }
                out[i] = idx;
            }
        }
        buf.writeVarInt(palette.size());
        for (Holder<Biome> biome : palette) {
            buf.writeVarInt(biomeIds.getId(biome));
        }
        for (int c = 0; c < this.columns.size(); c++) {
            CoarseSink.Column col = this.columns.get(c);
            buf.writeVarInt(col.sx());
            buf.writeVarInt(col.sz());
            writeHeights(buf, col.heights());
            int[] secondary = col.secondaryHeights();
            buf.writeBoolean(secondary != null);
            if (secondary != null) {
                writeHeights(buf, secondary);
            }
            int[] bIdx = mappedBiomes[c];
            boolean byteSized = palette.size() <= 256;
            for (int i = 0; i < GRID_SIZE; i++) {
                if (byteSized) {
                    buf.writeByte(bIdx[i]);
                } else {
                    buf.writeVarInt(bIdx[i]);
                }
            }
        }
    }

    private static void writeHeights(RegistryFriendlyByteBuf buf, int[] heights) {
        int prev = 0;
        for (int i = 0; i < GRID_SIZE; i++) {
            buf.writeVarInt(heights[i] - prev);
            prev = heights[i];
        }
    }

    private static int[] readHeights(RegistryFriendlyByteBuf buf) {
        int[] heights = new int[GRID_SIZE];
        int prev = 0;
        for (int i = 0; i < GRID_SIZE; i++) {
            prev += buf.readVarInt();
            heights[i] = prev;
        }
        return heights;
    }

    private static LodCoarseHorizonPayload read(RegistryFriendlyByteBuf buf) {
        IdMap<Holder<Biome>> biomeIds = buf.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
        ResourceKey<Level> dimension = buf.readResourceKey(Registries.DIMENSION);
        int level = buf.readByte();
        if (level < 1 || level > 4) {
            throw new IllegalArgumentException("Invalid coarse LOD level: " + level);
        }
        byte mode = buf.readByte();
        int count = buf.readByte() & 0xFF;
        if (count < 1 || count > MAX_COLUMNS) {
            throw new IllegalArgumentException("Invalid coarse column count: " + count);
        }
        int paletteSize = buf.readVarInt();
        if (paletteSize < 1 || paletteSize > GRID_SIZE * MAX_COLUMNS) {
            throw new IllegalArgumentException("Invalid biome palette size: " + paletteSize);
        }
        Holder<Biome>[] palette = CoarseSink.newBiomes(paletteSize);
        for (int i = 0; i < paletteSize; i++) {
            palette[i] = biomeIds.byIdOrThrow(buf.readVarInt());
        }
        boolean byteSized = paletteSize <= 256;
        List<CoarseSink.Column> columns = new ArrayList<>(count);
        for (int c = 0; c < count; c++) {
            int sx = buf.readVarInt();
            int sz = buf.readVarInt();
            int[] heights = readHeights(buf);
            @Nullable int[] secondary = buf.readBoolean() ? readHeights(buf) : null;
            Holder<Biome>[] biomes = CoarseSink.newBiomes(GRID_SIZE);
            for (int i = 0; i < GRID_SIZE; i++) {
                int idx = byteSized ? (buf.readByte() & 0xFF) : buf.readVarInt();
                if (idx < 0 || idx >= paletteSize) {
                    throw new IllegalArgumentException("Invalid biome palette index: " + idx + " (palette size " + paletteSize + ")");
                }
                biomes[i] = palette[idx];
            }
            columns.add(new CoarseSink.Column(sx, sz, heights, secondary, biomes));
        }
        return new LodCoarseHorizonPayload(dimension, level, mode, columns);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
