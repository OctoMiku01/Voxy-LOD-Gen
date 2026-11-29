package io.github.octomiku01.lodgen.client;

import io.github.octomiku01.lodgen.LodGen;
import io.github.octomiku01.lodgen.VoxyMarkerPayload;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.VoxyInstance;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

/**
 * Keeps the server's marker in Voxy's folder for this server (see {@link VoxyMarkerPayload}). Deleting Voxy's data
 * deletes the marker too, so the server learns on the next join that it has to send everything again. Only loaded
 * when Voxy is installed; used on the client thread only.
 */
final class VoxyMarker {
    private static final String FILE = "lodgen-marker";

    /** Whether the server already learned which marker this client has, since joining */
    private static boolean reported;
    /** A marker that came before Voxy was ready to say where its folder is */
    private static long pending;

    private VoxyMarker() {
    }

    static void tick(Minecraft client) {
        if (client.level == null || reported && pending == 0) {
            return;
        }
        Path folder = folder();
        if (folder == null) {
            return;
        }
        if (pending != 0) {
            write(folder, pending);
            pending = 0;
        }
        if (!reported && ClientPlayNetworking.canSend(VoxyMarkerPayload.State.TYPE)) {
            ClientPlayNetworking.send(new VoxyMarkerPayload.State(read(folder)));
            reported = true;
        }
    }

    static void receive(VoxyMarkerPayload payload) {
        Path folder = folder();
        if (folder == null) {
            pending = payload.marker();
        } else {
            write(folder, payload.marker());
        }
    }

    static void clear() {
        reported = false;
        pending = 0;
    }

    /** Where Voxy keeps the LODs of the server this client is on; null until Voxy is ready */
    private static @Nullable Path folder() {
        VoxyInstance instance = VoxyCommon.getInstance();
        return instance instanceof VoxyClientInstance client ? client.getStorageBasePath() : null;
    }

    private static long read(Path folder) {
        Path file = folder.resolve(FILE);
        try {
            return Files.exists(file) ? Long.parseUnsignedLong(Files.readString(file, StandardCharsets.UTF_8).trim(), 16) : 0;
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    private static void write(Path folder, long marker) {
        try {
            Files.createDirectories(folder);
            Files.writeString(folder.resolve(FILE), Long.toHexString(marker), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LodGen.LOGGER.warn("Could not keep the LOD Gen marker in {}: {}", folder, e.toString());
        }
    }
}
