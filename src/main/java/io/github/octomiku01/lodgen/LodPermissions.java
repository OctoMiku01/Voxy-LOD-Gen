package io.github.octomiku01.lodgen;

import java.util.function.Predicate;
import net.fabricmc.fabric.api.permission.v1.PermissionContextOwner;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/**
 * What a permission mod can allow or deny. Without one, or when it has no opinion, operators (permission level 2) may
 * do all of it and others nothing. LuckPerms writes the names with a dot instead of the colon: lodgen.status.all
 */
final class LodPermissions {
    static final Identifier STATUS_ALL = id("status.all");
    /** Pausing and resuming for everyone */
    static final Identifier PAUSE_ALL = id("pause.all");
    static final Identifier PERFORMANCE = id("performance");
    static final Identifier PREGEN = id("pregen");
    static final Identifier BENCH = id("bench");
    /** All of radius and mapRadius instead of playerRadius and playerMapRadius */
    static final Identifier FULL_REACH = id("fullreach");

    private LodPermissions() {
    }

    static Predicate<CommandSourceStack> require(Identifier permission) {
        return source -> check(source, permission, Commands.LEVEL_GAMEMASTERS.check(source.permissions()));
    }

    static boolean has(ServerPlayer player, Identifier permission) {
        return check(player, permission, Commands.LEVEL_GAMEMASTERS.check(player.permissions()));
    }

    private static boolean check(PermissionContextOwner owner, Identifier permission, boolean operator) {
        return owner.checkPermission(permission, operator);
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("lodgen", path);
    }
}
