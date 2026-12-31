package io.github.octomiku01.lodgen;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * Client to server: the sections of the horizon ({@link LodCoarseHorizonPayload}) that Voxy took. Only then does the
 * server remember them as done; what gets lost on the way (the player leaves or changes the dimension) is sent again.
 * <p>
 * Never sent the other way: that the client can receive this type tells the server that it confirms sections.
 */
public record HorizonReceiptPayload(ResourceKey<Level> dimension, List<Entry> entries) implements CustomPacketPayload {
    public static final Type<HorizonReceiptPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath(LodGen.MOD_ID, "horizon_receipt"));
    public static final StreamCodec<RegistryFriendlyByteBuf, HorizonReceiptPayload> CODEC = StreamCodec.ofMember(
            HorizonReceiptPayload::write, HorizonReceiptPayload::read);
    public static final int MAX_ENTRIES = 1024;

    /** @param key one L4 section column, or the L1 to L3 parent whose 2 x 2 columns were sent together */
    public record Entry(int level, long key) {
        public static Entry of(int level, CoarseSink.Column first) {
            int shift = level == 4 ? 0 : 1;
            return new Entry(level, LodGenerator.pack(first.sx() >> shift, first.sz() >> shift));
        }
    }

    private void write(RegistryFriendlyByteBuf buf) {
        buf.writeResourceKey(this.dimension);
        buf.writeVarInt(this.entries.size());
        for (Entry entry : this.entries) {
            buf.writeByte(entry.level());
            buf.writeLong(entry.key());
        }
    }

    private static HorizonReceiptPayload read(RegistryFriendlyByteBuf buf) {
        ResourceKey<Level> dimension = buf.readResourceKey(Registries.DIMENSION);
        int count = buf.readVarInt();
        if (count < 0 || count > MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid horizon receipt size: " + count);
        }
        List<Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int level = buf.readByte();
            if (level < 1 || level > 4) {
                throw new IllegalArgumentException("Invalid coarse LOD level: " + level);
            }
            entries.add(new Entry(level, buf.readLong()));
        }
        return new HorizonReceiptPayload(dimension, entries);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
