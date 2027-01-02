package io.github.octomiku01.lodgen.client;

import io.github.octomiku01.lodgen.UpdateCheck;
import java.net.URI;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;

/**
 * Tells the player in chat about a newer version, once per start, a few seconds after a world is joined: by then the
 * messages that come with joining are through, so this one is the newest
 */
final class UpdateNotice {
    private static boolean shown;
    private static boolean pending;
    private static long dueNanos;

    private UpdateNotice() {
    }

    static void joined() {
        if (!shown) {
            pending = true;
            dueNanos = System.nanoTime() + UpdateCheck.messageDelaySeconds() * 1_000_000_000L;
        }
    }

    static void left() {
        pending = false;
    }

    static void tick(Minecraft client) {
        UpdateCheck.Update update = UpdateCheck.update();
        if (shown || !pending || System.nanoTime() - dueNanos < 0 || update == null || client.level == null) {
            return;
        }
        shown = true;
        pending = false;
        String installed = FabricLoader.getInstance().getModContainer("lodgen")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString().split("\\+", 2)[0]).orElse("?");
        Component link = Component.translatable("lodgen.update.open").withStyle(style -> style
                .withColor(ChatFormatting.AQUA).withUnderlined(true).withClickEvent(new ClickEvent.OpenUrl(URI.create(update.page()))));
        Component message = Component.translatable("lodgen.update.available",
                update.version(), installed).append(" ").append(link);
        client.gui.hud.getChat().addClientSystemMessage(message);
    }
}
