package io.github.octomiku01.lodgen;

import io.netty.buffer.Unpooled;
import java.util.Arrays;
import java.util.zip.CRC32C;
import net.minecraft.core.Holder;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.jetbrains.annotations.Nullable;

/**
 * The generated terrain of one chunk, ready for Voxy: its sections from the bottom of the world up to just above the
 * terrain, each with its sky and block light. Built once and shared by everyone who needs it, so it must not change.
 */
public final class LodChunk {
    /** Sky light of a section that lies completely above the terrain. Shared, never modified. */
    static final DataLayer FULL_SKY_LIGHT = new DataLayer(15);

    private static final int LIGHT_NONE = 0;
    private static final int LIGHT_FULL = 1;
    private static final int LIGHT_DATA = 2;

    public interface SectionConsumer {
        void accept(int sectionY, LevelChunkSection section, @Nullable DataLayer skyLight, @Nullable DataLayer blockLight);
    }

    final int x;
    final int z;
    private final int minSectionY;
    /** Null for a LOD from the cache, which only has {@link #encoded}; see {@link #forEachSection} */
    private final LevelChunkSection @Nullable [] sections;
    private final @Nullable DataLayer @Nullable [] skyLight;
    private final @Nullable DataLayer @Nullable [] blockLight;
    private final @Nullable PalettedContainerFactory containers;
    private byte @Nullable [] encoded;
    private long contentHash;
    /** For a LOD from the cache: whether it has features */
    final boolean cachedWithFeatures;

    LodChunk(int x, int z, int minSectionY, LevelChunkSection[] sections, @Nullable DataLayer[] skyLight, @Nullable DataLayer[] blockLight) {
        this(x, z, minSectionY, sections, skyLight, blockLight, false);
    }

    private LodChunk(int x, int z, int minSectionY, LevelChunkSection[] sections, @Nullable DataLayer[] skyLight, @Nullable DataLayer[] blockLight,
            boolean cachedWithFeatures) {
        this.x = x;
        this.z = z;
        this.minSectionY = minSectionY;
        this.sections = sections;
        this.skyLight = skyLight;
        this.blockLight = blockLight;
        this.containers = null;
        this.cachedWithFeatures = cachedWithFeatures;
    }

    /**
     * A LOD read back from {@link LodCache} that was written with another numbering of block states and biomes: read
     * with that one ({@code from}, see {@link LodCache#factoryFor}) and copied into sections of the numbering now
     */
    static LodChunk translated(int x, int z, byte[] encoded, PalettedContainerFactory from, PalettedContainerFactory now, boolean withFeatures) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(encoded));
        int minSectionY = buf.readVarInt();
        int count = buf.readVarInt();
        LevelChunkSection[] sections = new LevelChunkSection[count];
        DataLayer[] skyLight = new DataLayer[count];
        DataLayer[] blockLight = new DataLayer[count];
        for (int i = 0; i < count; i++) {
            LevelChunkSection old = new LevelChunkSection(from);
            old.read(buf);
            skyLight[i] = readLight(buf);
            blockLight[i] = readLight(buf);
            PalettedContainer<BlockState> states = now.createForBlockStates();
            PalettedContainer<BlockState> oldStates = old.getStates();
            for (int y = 0; y < 16; y++) {
                for (int z1 = 0; z1 < 16; z1++) {
                    for (int x1 = 0; x1 < 16; x1++) {
                        states.set(x1, y, z1, oldStates.get(x1, y, z1));
                    }
                }
            }
            PalettedContainer<Holder<Biome>> biomes = now.createForBiomes();
            PalettedContainerRO<Holder<Biome>> oldBiomes = old.getBiomes();
            for (int y = 0; y < 4; y++) {
                for (int z1 = 0; z1 < 4; z1++) {
                    for (int x1 = 0; x1 < 4; x1++) {
                        biomes.set(x1, y, z1, oldBiomes.get(x1, y, z1));
                    }
                }
            }
            sections[i] = new LevelChunkSection(states, biomes);
            sections[i].recalcBlockCounts();
        }
        return new LodChunk(x, z, minSectionY, sections, skyLight, blockLight, withFeatures);
    }

    private LodChunk(int x, int z, byte[] encoded, PalettedContainerFactory containers, boolean withFeatures) {
        this.x = x;
        this.z = z;
        this.minSectionY = 0;
        this.sections = null;
        this.skyLight = null;
        this.blockLight = null;
        this.containers = containers;
        this.encoded = encoded;
        this.cachedWithFeatures = withFeatures;
    }

    /** A LOD read back from {@link LodCache}, as {@link #encoded()} gave it */
    static LodChunk fromEncoded(int x, int z, byte[] encoded, PalettedContainerFactory containers, boolean withFeatures) {
        return new LodChunk(x, z, encoded, containers, withFeatures);
    }

    public void forEachSection(SectionConsumer consumer) {
        if (this.sections == null) {
            decode(this.encoded, this.containers, consumer);
            return;
        }
        for (int i = 0; i < this.sections.length; i++) {
            consumer.accept(this.minSectionY + i, this.sections[i], this.skyLight[i], this.blockLight[i]);
        }
    }

    /** The network form, in the vanilla section format. Serialized on first use and then reused for every player. */
    synchronized byte[] encoded() {
        if (this.encoded == null) {
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            buf.writeVarInt(this.minSectionY);
            buf.writeVarInt(this.sections.length);
            for (int i = 0; i < this.sections.length; i++) {
                this.sections[i].write(buf);
                writeLight(buf, this.skyLight[i]);
                writeLight(buf, this.blockLight[i]);
            }
            this.encoded = new byte[buf.readableBytes()];
            buf.readBytes(this.encoded);
            buf.release();
        }
        return this.encoded;
    }

    private static void writeLight(FriendlyByteBuf buf, @Nullable DataLayer light) {
        if (light == null) {
            buf.writeByte(LIGHT_NONE);
        } else if (light == FULL_SKY_LIGHT) {
            buf.writeByte(LIGHT_FULL);
        } else {
            buf.writeByte(LIGHT_DATA);
            buf.writeBytes(light.getData());
        }
    }

    private static @Nullable DataLayer readLight(FriendlyByteBuf buf) {
        return switch (buf.readByte()) {
            case LIGHT_FULL -> FULL_SKY_LIGHT;
            case LIGHT_DATA -> {
                byte[] bytes = new byte[DataLayer.SIZE];
                buf.readBytes(bytes);
                yield new DataLayer(bytes);
            }
            default -> null;
        };
    }

    /** Identifies the content: a chunk saved again without changes gives the same value */
    synchronized long contentHash() {
        if (this.contentHash == 0) {
            byte[] data = this.encoded();
            CRC32C crc = new CRC32C();
            crc.update(data);
            this.contentHash = crc.getValue() << 32 | Arrays.hashCode(data) & 0xFFFFFFFFL;
        }
        return this.contentHash;
    }

    /** Reads {@link #encoded()} back, on the receiving client. */
    public static void decode(byte[] data, PalettedContainerFactory containers, SectionConsumer consumer) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
        int minSectionY = buf.readVarInt();
        int count = buf.readVarInt();
        for (int i = 0; i < count; i++) {
            LevelChunkSection section = new LevelChunkSection(containers);
            section.read(buf);
            DataLayer skyLight = readLight(buf);
            DataLayer blockLight = readLight(buf);
            consumer.accept(minSectionY + i, section, skyLight, blockLight);
        }
    }
}
