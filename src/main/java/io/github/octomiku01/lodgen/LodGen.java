package io.github.octomiku01.lodgen;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import java.util.Locale;
import java.util.function.Supplier;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LodGen implements ModInitializer {
    public static final String MOD_ID = "lodgen";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    /** Chunks around where /lodgen bench runs, without a radius given */
    private static final int BENCH_RADIUS = 32;

    private static @Nullable LodGenerator generator;
    private static @Nullable FarPlayers farPlayers;

    @Override
    public void onInitialize() {
        UpdateCheck.start();
        PayloadTypeRegistry.clientboundPlay().register(LodChunkPayload.TYPE, LodChunkPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(LodCoarseHorizonPayload.TYPE, LodCoarseHorizonPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(HorizonStylesPayload.TYPE, HorizonStylesPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(HorizonReceiptPayload.TYPE, HorizonReceiptPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(HorizonReceiptPayload.TYPE, HorizonReceiptPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(HorizonReceiptPayload.TYPE, (payload, context) -> {
            LodHorizon horizon = generator == null ? null : generator.horizon();
            if (horizon != null) {
                horizon.received(context.player().getUUID(), payload);
            }
        });
        PayloadTypeRegistry.clientboundPlay().register(FarEntitiesPayload.TYPE, FarEntitiesPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MapPlayersPayload.TYPE, MapPlayersPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MapPlayersPayload.TYPE_FACING, MapPlayersPayload.CODEC_FACING);
        PayloadTypeRegistry.clientboundPlay().register(MapStructuresPayload.TYPE, MapStructuresPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MapProgressPayload.TYPE, MapProgressPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(MapProgressPayload.Request.TYPE, MapProgressPayload.Request.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(MapProgressPayload.Request.TYPE, (payload, context) -> {
            if (generator != null) {
                generator.requestProgress(context.player());
            }
        });
        PayloadTypeRegistry.clientboundPlay().register(VoxyMarkerPayload.TYPE, VoxyMarkerPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(VoxyMarkerPayload.State.TYPE, VoxyMarkerPayload.State.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(VoxyMarkerPayload.State.TYPE, (payload, context) -> {
            if (generator != null) {
                generator.voxyMarker(context.player(), payload.marker());
            }
        });
        PayloadTypeRegistry.serverboundPlay().register(MapFocusPayload.TYPE, MapFocusPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(MapFocusPayload.TYPE, (payload, context) -> {
            if (generator != null) {
                generator.setMapFocus(context.player(), payload);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (generator != null) {
                generator.onPlayerDisconnect(handler.getPlayer().getUUID());
            }
        });
        ServerLevelEvents.UNLOAD.register((server, level) -> {
            if (generator != null) {
                generator.onWorldUnload(level.dimension());
            }
            StructureMarkers.unload(level.dimension());
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            // Benchmark mode (-Dlodgen.benchmark=true) measures generation speed without Voxy and without a player
            boolean benchmark = Boolean.getBoolean("lodgen.benchmark");
            LodConfig config = LodConfig.load();
            if (Boolean.getBoolean("lodgen.horizonBench")) {
                new LodWorkerThread(() -> {
                    LodBench.runHorizonSelfTest(server, config);
                    server.execute(() -> server.halt(false));
                }, "LodGen-HorizonBench").start();
                return;
            }
            StructureMarkers.start(server);
            if (config.enabled) {
                generator = new LodGenerator(server, config, benchmark);
            }
            startFarPlayers(server, config);
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            LodPregen.stopQuietly();
            if (generator != null) {
                generator.stop();
                generator = null;
            }
            HorizonStyles.clearServer();
            StructureMarkers.stop();
            farPlayers = null;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (generator != null) {
                generator.onServerTick();
                if (server.getTickCount() % 20 == 0) {
                    generator.sendMapPlayers();
                }
                if (server.getTickCount() % 1200 == 0) {
                    StructureMarkers.save();
                }
            }
            if (farPlayers != null) {
                farPlayers.tick();
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                Commands.literal("lodgen")
                        .executes(LodGen::status)
                        .then(Commands.literal("status").executes(LodGen::status)
                                .then(Commands.literal("all").requires(LodPermissions.require(LodPermissions.STATUS_ALL)).executes(LodGen::statusAll)))
                        .then(Commands.literal("pause").executes(context -> setPaused(context, true))
                                .then(Commands.literal("all").requires(LodPermissions.require(LodPermissions.PAUSE_ALL))
                                        .executes(context -> setPausedAll(context, true))))
                        .then(Commands.literal("resume").executes(context -> setPaused(context, false))
                                .then(Commands.literal("all").requires(LodPermissions.require(LodPermissions.PAUSE_ALL))
                                        .executes(context -> setPausedAll(context, false))))
                        .then(Commands.literal("reset").executes(LodGen::reset))
                        .then(Commands.literal("compare").executes(LodGen::compare))
                        .then(performanceCommand())
                        .then(Commands.literal("pregen").requires(LodPermissions.require(LodPermissions.PREGEN))
                                .executes(context -> pregen(context, LodPregen.defaultRadius(LodConfig.read())))
                                .then(Commands.literal("stop").executes(context -> reply(context, LodPregen.stop())))
                                .then(Commands.argument("radius", IntegerArgumentType.integer(1, 8192))
                                        .executes(context -> pregen(context, IntegerArgumentType.getInteger(context, "radius")))))
                        .then(Commands.literal("bench").requires(LodPermissions.require(LodPermissions.BENCH))
                                .executes(context -> bench(context, BENCH_RADIUS))
                                .then(Commands.argument("radius", IntegerArgumentType.integer(1, 256))
                                        .executes(context -> bench(context, IntegerArgumentType.getInteger(context, "radius")))))
        ));
    }

    /** One line about the generation of the world this game hosts, for the F3 screen; null if it does not generate */
    public static @Nullable String debugLine() {
        LodGenerator current = generator;
        return current == null ? null : current.debugLine();
    }

    /** The client tells which graphics card it renders with, for the file /lodgen bench writes */
    public static void setGpuInfo(Supplier<String> gpu) {
        LodBenchReport.setGpu(gpu);
    }

    /** Applies changed settings: the generator starts over with them, keeping every player's progress */
    public static void restart(MinecraftServer server) {
        server.execute(() -> {
            boolean benchmark = Boolean.getBoolean("lodgen.benchmark");
            LodPregen.stopQuietly();
            if (generator != null) {
                generator.stop();
                generator = null;
            }
            LodConfig config = LodConfig.load();
            if (config.enabled) {
                generator = new LodGenerator(server, config, benchmark);
            }
            if (farPlayers != null) {
                farPlayers.stop();
            }
            startFarPlayers(server, config);
        });
    }

    private static void startFarPlayers(MinecraftServer server, LodConfig config) {
        farPlayers = config.farPlayers && config.sendToPlayers ? new FarPlayers(server, config.radius) : null;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> performanceCommand() {
        LiteralArgumentBuilder<CommandSourceStack> command = Commands.literal("performance")
                .requires(LodPermissions.require(LodPermissions.PERFORMANCE))
                .executes(LodGen::showPerformance);
        for (LodPerformance level : LodPerformance.values()) {
            if (level != LodPerformance.CUSTOM) {
                command.then(Commands.literal(level.name().toLowerCase(Locale.ROOT)).executes(context -> setPerformance(context, level)));
            }
        }
        command.then(Commands.literal("custom").then(Commands.argument("threads", IntegerArgumentType.integer(1, LodPerformance.CORES))
                .executes(context -> setCustomThreads(context, IntegerArgumentType.getInteger(context, "threads")))));
        return command;
    }

    private static int showPerformance(CommandContext<CommandSourceStack> context) {
        LodConfig config = LodConfig.read();
        MutableComponent text = LodChat.tag().append(Component.literal("Performance  ").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                .append(LodChat.value(config.performance.name().toLowerCase(Locale.ROOT)))
                .append(LodChat.label(" (" + config.workerThreads() + " of " + LodPerformance.CORES + " threads)"));
        for (LodPerformance level : LodPerformance.values()) {
            if (level != LodPerformance.CUSTOM) {
                text.append(LodChat.newLine()).append(LodChat.label("  " + level.name().toLowerCase(Locale.ROOT) + "  "))
                        .append(LodChat.value(level.threads())).append(LodChat.label(" threads"));
            }
        }
        return reply(context, text);
    }

    private static int setPerformance(CommandContext<CommandSourceStack> context, LodPerformance level) {
        LodConfig config = LodConfig.load();
        config.performance = level;
        config.save();
        if (generator != null) {
            generator.applyPerformance(config);
        }
        return reply(context, LodChat.success("Performance set to " + level.name().toLowerCase(Locale.ROOT) + " (" + config.workerThreads() + " threads)"));
    }

    private static int setCustomThreads(CommandContext<CommandSourceStack> context, int threads) {
        LodConfig config = LodConfig.load();
        config.performance = LodPerformance.CUSTOM;
        config.threads = threads;
        config.save();
        if (generator != null) {
            generator.applyPerformance(config);
        }
        return reply(context, LodChat.success("Performance set to custom (" + config.workerThreads() + " threads)"));
    }

    private static int status(CommandContext<CommandSourceStack> context) {
        reply(context, generator == null ? notRunning() : generator.statusMessage(context.getSource().getPlayer()));
        String pregen = LodPregen.status();
        if (pregen != null) {
            reply(context, LodChat.info("Preparing (/lodgen pregen): " + pregen));
        }
        return 1;
    }

    // Admins: every player, how far they get LODs and how much work they cause
    private static int statusAll(CommandContext<CommandSourceStack> context) {
        return reply(context, generator == null ? notRunning() : generator.statusAllMessage());
    }

    // Prepares the structures and the horizon around where the command runs, see LodPregen
    private static int pregen(CommandContext<CommandSourceStack> context, int radius) {
        return reply(context, LodPregen.start(context.getSource(), generator, LodConfig.read(), radius));
    }

    private static int setPaused(CommandContext<CommandSourceStack> context, boolean paused) {
        if (generator == null) {
            return reply(context, notRunning());
        }
        ServerPlayer player = context.getSource().getPlayer();
        if (player == null) {
            return setPausedAll(context, paused);
        }
        if (!paused && generator.isPaused() && !generator.isPaused(player.getUUID())) {
            if (LodPermissions.has(player, LodPermissions.PAUSE_ALL)) {
                return setPausedAll(context, false);
            }
            return reply(context, LodChat.warning("Paused for everyone by an operator"));
        }
        if (!generator.setPaused(player, paused)) {
            return reply(context, LodChat.warning("You get no LODs: this mod or Voxy is missing on your client"));
        }
        return reply(context, paused ? LodChat.warning("Your LODs are paused, /lodgen resume continues")
                : LodChat.success("Resumed" + (generator.isPaused() ? " (still paused for everyone by an operator)" : "")));
    }

    private static int setPausedAll(CommandContext<CommandSourceStack> context, boolean paused) {
        if (generator == null) {
            return reply(context, notRunning());
        }
        generator.setPaused(paused);
        return reply(context, paused ? LodChat.warning("Paused for everyone, /lodgen resume all continues")
                : LodChat.success("Resumed for everyone"));
    }

    // e.g. after deleting Voxy's data: all LODs of the current dimension are sent again
    private static int reset(CommandContext<CommandSourceStack> context) {
        ServerPlayer player = context.getSource().getPlayer();
        if (generator == null) {
            return reply(context, notRunning());
        }
        if (player == null) {
            return reply(context, LodChat.error("Only players can reset their LODs"));
        }
        return reply(context, generator.reset(player) ? LodChat.success("Your LODs in this dimension will be generated again")
                : LodChat.warning("You get no LODs: this mod or Voxy is missing on your client"));
    }

    // Diagnostics: how well the LODs around the player match the real chunks there
    private static int compare(CommandContext<CommandSourceStack> context) {
        ServerPlayer player = context.getSource().getPlayer();
        if (player == null) {
            return reply(context, LodChat.error("Only players can compare"));
        }
        LodCompare.start(context.getSource(), player);
        return 1;
    }

    // Measures generation speed around where the command runs, see LodBench
    private static int bench(CommandContext<CommandSourceStack> context, int radius) {
        LodBench.start(context.getSource(), radius, LodConfig.read(), generator);
        return 1;
    }

    private static Component notRunning() {
        return LodChat.error("Not running: LOD generation is turned off in the settings");
    }

    private static int reply(CommandContext<CommandSourceStack> context, Component message) {
        context.getSource().sendSuccess(() -> message, false);
        return 1;
    }
}
