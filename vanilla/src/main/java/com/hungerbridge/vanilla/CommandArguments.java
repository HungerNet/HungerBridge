package com.hungerbridge.vanilla;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;

/**
 * Word and long command arguments on every supported Minecraft version. 26.4 replaced
 * Brigadier's argument types with its own ({@code net.minecraft.commands.arguments}), which
 * older versions do not have; they are looked up by name so one class works on both.
 */
final class CommandArguments {

    private CommandArguments() {}

    static ArgumentType<?> wordArgument() {
        try {
            return (ArgumentType<?>) Class.forName("net.minecraft.commands.arguments.StringArgument")
                    .getMethod("word")
                    .invoke(null);
        } catch (ReflectiveOperationException ignored) {
            return StringArgumentType.word();
        }
    }

    static ArgumentType<?> longArgument() {
        try {
            return (ArgumentType<?>) Class.forName("net.minecraft.commands.arguments.LongArgument")
                    .getMethod("longArg", long.class)
                    .invoke(null, 0L);
        } catch (ReflectiveOperationException ignored) {
            return LongArgumentType.longArg(0);
        }
    }

    static String getWord(CommandContext<?> context, String name) {
        try {
            Class<?> type = Class.forName("net.minecraft.commands.arguments.StringArgument");
            return (String) type.getMethod("getString", CommandContext.class, String.class).invoke(null, context, name);
        } catch (ReflectiveOperationException ignored) {
            return StringArgumentType.getString(context, name);
        }
    }

    static long getLong(CommandContext<?> context, String name) {
        try {
            Class<?> type = Class.forName("net.minecraft.commands.arguments.LongArgument");
            return (long) type.getMethod("getLong", CommandContext.class, String.class).invoke(null, context, name);
        } catch (ReflectiveOperationException ignored) {
            return LongArgumentType.getLong(context, name);
        }
    }
}
