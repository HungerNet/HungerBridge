package com.hungerbridge.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/** Minecraft 1.21.x implementation of the version seam (selected by the version build script). */
public final class FabricCompat {

    private FabricCompat() {}

    public static CommandDispatcher<CommandSourceStack> dispatcher(MinecraftServer server) {
        return server.getCommands().getDispatcher();
    }

    public static void reloadCommands(MinecraftServer server) {}

    public static ArgumentType<?> wordArgument() {
        return StringArgumentType.word();
    }

    public static ArgumentType<?> longArgument() {
        return LongArgumentType.longArg(0);
    }

    public static String getWord(CommandContext<?> context, String name) {
        return StringArgumentType.getString(context, name);
    }

    public static long getLong(CommandContext<?> context, String name) {
        return LongArgumentType.getLong(context, name);
    }

    /** Absolute overworld day-time ticks. */
    static long dayTime(ServerLevel level) {
        return level.getDayTime();
    }
}