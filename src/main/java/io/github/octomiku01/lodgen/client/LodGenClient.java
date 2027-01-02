package io.github.octomiku01.lodgen.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.DeviceInfo;
import com.mojang.blaze3d.systems.GpuDevice;
import io.github.octomiku01.lodgen.LodGen;
import io.github.octomiku01.lodgen.FarEntitiesPayload;
import io.github.octomiku01.lodgen.HorizonReceiptPayload;
import io.github.octomiku01.lodgen.HorizonStyles;
import io.github.octomiku01.lodgen.HorizonStylesPayload;
import io.github.octomiku01.lodgen.LodChunkPayload;
import io.github.octomiku01.lodgen.LodCoarseHorizonPayload;
import io.github.octomiku01.lodgen.VoxyMarkerPayload;
import io.github.octomiku01.lodgen.MapPlayersPayload;
import io.github.octomiku01.lodgen.MapProgressPayload;
import io.github.octomiku01.lodgen.MapStructuresPayload;
import io.github.octomiku01.lodgen.client.map.MapPlayers;
import io.github.octomiku01.lodgen.client.map.MapProgress;
import io.github.octomiku01.lodgen.client.map.MapStructures;
import io.github.octomiku01.lodgen.client.map.MapScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

public class LodGenClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        LodDebugEntry.register();
        LodGen.setGpuInfo(() -> {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device == null) {
                return "unknown";
            }
            DeviceInfo info = device.getDeviceInfo();
            return info.name() + " (" + info.vendorName() + ", " + info.backendName() + ", driver " + info.driverInfo() + ")";
        });
        ClientLifecycleEvents.CLIENT_STARTED.register(LodDebugEntry::showByDefault);
        if (!FabricLoader.getInstance().isModLoaded("voxy")) {
            ClientTickEvents.END_CLIENT_TICK.register(VoxyMissingNotice::tick);
        }
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> UpdateNotice.joined());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> UpdateNotice.left());
        ClientTickEvents.END_CLIENT_TICK.register(UpdateNotice::tick);
        // Without a receiver the server sees that this client cannot use LODs and sends none
        if (FabricLoader.getInstance().isModLoaded("voxy")) {
            ClientPlayNetworking.registerGlobalReceiver(LodChunkPayload.TYPE, (payload, context) -> ClientLodReceiver.receive(payload, context.client()));
            ClientTickEvents.END_CLIENT_TICK.register(ClientLodReceiver::tick);
            ClientPlayNetworking.registerGlobalReceiver(LodCoarseHorizonPayload.TYPE, (payload, context) -> ClientHorizonReceiver.receive(payload, context.client()));
            // Never comes: tells the server that this client confirms the horizon
            ClientPlayNetworking.registerGlobalReceiver(HorizonReceiptPayload.TYPE, (payload, context) -> { });
            ClientPlayNetworking.registerGlobalReceiver(HorizonStylesPayload.TYPE, (payload, context) -> HorizonStyles.putClient(payload.styles()));
            ClientTickEvents.END_CLIENT_TICK.register(ClientHorizonReceiver::tick);
            // Tells the server when Voxy's data for it was deleted, so it sends everything again
            ClientPlayNetworking.registerGlobalReceiver(VoxyMarkerPayload.TYPE, (payload, context) -> VoxyMarker.receive(payload));
            ClientTickEvents.END_CLIENT_TICK.register(VoxyMarker::tick);
            ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
                MapScreen.forceClose(client);
                ClientLodReceiver.clear();
                ClientHorizonReceiver.clear();
                HorizonStyles.clearClient();
                VoxyMarker.clear();
                FarEntities.reset();
                MapPlayers.clear();
                MapStructures.clear();
                MapProgress.clear();
            });
            ClientLifecycleEvents.CLIENT_STOPPING.register(MapScreen::forceClose);
            ClientPlayNetworking.registerGlobalReceiver(FarEntitiesPayload.TYPE, (payload, context) -> FarEntities.receive(payload, context.client()));
            ClientTickEvents.END_CLIENT_TICK.register(FarEntities::tick);
            LevelRenderEvents.COLLECT_SUBMITS.register(FarEntities::render);

            // The 3D map is what Voxy renders, seen from high above
            ClientPlayNetworking.registerGlobalReceiver(MapPlayersPayload.TYPE, (payload, context) -> MapPlayers.receive(payload));
            ClientPlayNetworking.registerGlobalReceiver(MapPlayersPayload.TYPE_FACING, (payload, context) -> MapPlayers.receive(payload));
            ClientPlayNetworking.registerGlobalReceiver(MapStructuresPayload.TYPE, (payload, context) -> MapStructures.receive(payload));
            ClientPlayNetworking.registerGlobalReceiver(MapProgressPayload.TYPE, (payload, context) -> MapProgress.receive(payload));
            KeyMapping openMap = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.lodgen.map", InputConstants.Type.KEYSYM,
                    GLFW.GLFW_KEY_M, KeyMapping.Category.register(Identifier.fromNamespaceAndPath("lodgen", "main"))));
            ClientTickEvents.END_CLIENT_TICK.register(client -> {
                MapScreen.tickKeptOpen(client);
                while (openMap.consumeClick()) {
                    if (client.gui.screen() == null && client.level != null) {
                        client.gui.setScreen(new MapScreen(openMap));
                    }
                }
            });
        }
    }
}
