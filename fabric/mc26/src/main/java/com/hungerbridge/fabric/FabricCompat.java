package com.hungerbridge.fabric;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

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

    /** Absolute overworld day-time ticks (overworld clock). */
    static long dayTime(ServerLevel level) {
        return level.getOverworldClockTime();
    }
}