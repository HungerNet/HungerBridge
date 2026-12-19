package com.hungerbridge.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.List;

/**
 * Minecraft 26.x implementation of the version seam (selected by the version build script).
 * 26.1 replaced the level day-time counter with world clocks.
 */
public final class FabricCompat {

    private static volatile CommandDispatcher<CommandSourceStack> dispatcher;

    private FabricCompat() {}

    public static void captureDispatcher(CommandDispatcher<CommandSourceStack> value) {
        dispatcher = value;
    }

    public static CommandDispatcher<CommandSourceStack> dispatcher(MinecraftServer server) {
        try {
            Object commands = server.getCommands();
            java.lang.reflect.Method getDispatcher = commands.getClass().getMethod("getDispatcher");
            @SuppressWarnings("unchecked")
            CommandDispatcher<CommandSourceStack> direct =
                    (CommandDispatcher<CommandSourceStack>) getDispatcher.invoke(commands);
            if (direct != null) return direct;
        } catch (ReflectiveOperationException ignored) {
            // 26.4 removed getDispatcher(); use the capture mixin fallback.
        }
        return dispatcher;
    }

    public static ArgumentType<?> wordArgument() {
        try {
            return (ArgumentType<?>) Class.forName("net.minecraft.commands.arguments.StringArgument")
                    .getMethod("word")
                    .invoke(null);
        } catch (ReflectiveOperationException ignored) {
            return StringArgumentType.word();
        }
    }

    public static ArgumentType<?> longArgument() {
        try {
            return (ArgumentType<?>) Class.forName("net.minecraft.commands.arguments.LongArgument")
                    .getMethod("longArg", long.class)
                    .invoke(null, 0L);
        } catch (ReflectiveOperationException ignored) {
            return LongArgumentType.longArg(0);
        }
    }

    public static String getWord(CommandContext<?> context, String name) {
        try {
            Class<?> type = Class.forName("net.minecraft.commands.arguments.StringArgument");
            return (String) type.getMethod("getString", CommandContext.class, String.class).invoke(null, context, name);
        } catch (ReflectiveOperationException ignored) {
            return StringArgumentType.getString(context, name);
        }
    }

    public static long getLong(CommandContext<?> context, String name) {
        try {
            Class<?> type = Class.forName("net.minecraft.commands.arguments.LongArgument");
            return (long) type.getMethod("getLong", CommandContext.class, String.class).invoke(null, context, name);
        } catch (ReflectiveOperationException ignored) {
            return LongArgumentType.getLong(context, name);
        }
    }

    public static void reloadCommands(MinecraftServer server) {
        try {
            MinecraftServer.class.getMethod("reloadResources", java.util.Collection.class).invoke(server, List.of());
        } catch (ReflectiveOperationException ignored) {
            // Older 26.x targets have no reloadResources(Collection) API.
        }
    }

    /** Absolute overworld day-time ticks (overworld clock). */
    static long dayTime(ServerLevel level) {
        return level.getOverworldClockTime();
    }
}