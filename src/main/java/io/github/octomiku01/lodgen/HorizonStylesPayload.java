package io.github.octomiku01.lodgen;

import java.util.HashMap;
import java.util.Map;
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
import net.minecraft.world.level.block.state.BlockState;

/**
 * Server to client: compact per-dimension biome style table (~2-3 KiB) sent once per player & dimension so clients
 * render modded biomes, surface rules, trees and custom dimensions accurately in the fast coarse horizon without
 * per-column overhead or access to server-side worldgen rules.
 */
public record HorizonStylesPayload(HorizonStyles.DimensionStyles styles) implements CustomPacketPayload {
    public static final Type<HorizonStylesPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath(LodGen.MOD_ID, "horizon_styles"));
    public static final StreamCodec<RegistryFriendlyByteBuf, HorizonStylesPayload> CODEC = StreamCodec.ofMember(
            HorizonStylesPayload::write, HorizonStylesPayload::read);

    private void write(RegistryFriendlyByteBuf buf) {
        IdMap<Holder<Biome>> biomeIds = buf.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
        HorizonStyles.DimensionStyles s = this.styles;
        buf.writeResourceKey(s.dimension());
        buf.writeByte(s.mode());
        buf.writeVarInt(HorizonStyles.stateId(s.defaultBlock()));
        buf.writeVarInt(HorizonStyles.stateId(s.defaultFluid()));
        buf.writeVarInt(s.seaLevel());
        buf.writeVarInt(s.biomes().size());
        for (Map.Entry<Holder<Biome>, HorizonStyles.BiomeStyle> entry : s.biomes().entrySet()) {
            int biomeId = biomeIds.getId(entry.getKey());
            HorizonStyles.BiomeStyle bs = entry.getValue();
            buf.writeVarInt(biomeId);
            buf.writeVarInt(HorizonStyles.stateId(bs.topBlock()));
            buf.writeVarInt(HorizonStyles.stateId(bs.highTopBlock()));
            buf.writeVarInt(bs.highElevationY() == HorizonStyles.NO_HIGH_BAND ? Integer.MIN_VALUE : bs.highElevationY());
            buf.writeVarInt(HorizonStyles.stateId(bs.fillerBlock()));
            buf.writeVarInt(HorizonStyles.stateId(bs.underwaterBlock()));
            buf.writeVarInt(HorizonStyles.stateId(bs.deepBlock()));
            buf.writeVarInt(HorizonStyles.stateId(bs.trunkBlock()));
            buf.writeVarInt(HorizonStyles.stateId(bs.leavesBlock()));
            buf.writeByte(bs.treeShape());
            buf.writeByte(bs.treeDensity());
            buf.writeByte(bs.treeHeight());
            buf.writeByte(bs.flags());
        }
    }

    private static HorizonStylesPayload read(RegistryFriendlyByteBuf buf) {
        IdMap<Holder<Biome>> biomeIds = buf.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
        ResourceKey<Level> dimension = buf.readResourceKey(Registries.DIMENSION);
        byte mode = buf.readByte();
        BlockState defaultBlock = HorizonStyles.stateFromId(buf.readVarInt());
        BlockState defaultFluid = HorizonStyles.stateFromId(buf.readVarInt());
        int seaLevel = buf.readVarInt();
        int count = buf.readVarInt();
        if (count < 0 || count > 65536) {
            throw new IllegalArgumentException("Invalid horizon biome style count: " + count);
        }
        Map<Holder<Biome>, HorizonStyles.BiomeStyle> biomes = new HashMap<>(count);
        for (int i = 0; i < count; i++) {
            int biomeId = buf.readVarInt();
            Holder<Biome> holder = biomeIds.byId(biomeId);
            BlockState top = HorizonStyles.stateFromId(buf.readVarInt());
            BlockState highTop = HorizonStyles.stateFromId(buf.readVarInt());
            int rawHighY = buf.readVarInt();
            int highY = rawHighY == Integer.MIN_VALUE ? HorizonStyles.NO_HIGH_BAND : rawHighY;
            BlockState filler = HorizonStyles.stateFromId(buf.readVarInt());
            BlockState underwater = HorizonStyles.stateFromId(buf.readVarInt());
            BlockState deep = HorizonStyles.stateFromId(buf.readVarInt());
            BlockState trunk = HorizonStyles.stateFromId(buf.readVarInt());
            BlockState leaves = HorizonStyles.stateFromId(buf.readVarInt());
            byte shape = buf.readByte();
            int density = buf.readByte() & 0xFF;
            int height = buf.readByte() & 0xFF;
            byte flags = buf.readByte();
            if (holder != null) {
                biomes.put(holder, new HorizonStyles.BiomeStyle(top, highTop, highY, filler, underwater, deep,
                        trunk, leaves, shape, density, height, flags));
            }
        }
        return new HorizonStylesPayload(new HorizonStyles.DimensionStyles(
                dimension, mode, defaultBlock, defaultFluid, seaLevel, Map.copyOf(biomes)));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
