package io.github.octomiku01.lodgen;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Server to client: the marker to keep next to Voxy's data for this server. It tells whether a player's Voxy still
 * has the LODs this server sent them: on joining, the client sends back the one it finds there ({@link State}); when
 * it is missing or another one, Voxy's data was deleted or is new, and the server sends everything again.
 */
public record VoxyMarkerPayload(long marker) implements CustomPacketPayload {
    public static final Type<VoxyMarkerPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath(LodGen.MOD_ID, "voxy_marker"));
    public static final StreamCodec<RegistryFriendlyByteBuf, VoxyMarkerPayload> CODEC =
            StreamCodec.of((buf, payload) -> buf.writeLong(payload.marker), buf -> new VoxyMarkerPayload(buf.readLong()));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    /** Client to server, once Voxy is ready after joining: the marker found with Voxy's data, 0 if there is none */
    public record State(long marker) implements CustomPacketPayload {
        public static final Type<State> TYPE = new Type<>(Identifier.fromNamespaceAndPath(LodGen.MOD_ID, "voxy_state"));
        public static final StreamCodec<RegistryFriendlyByteBuf, State> CODEC =
                StreamCodec.of((buf, payload) -> buf.writeLong(payload.marker), buf -> new State(buf.readLong()));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
