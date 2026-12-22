package com.hungerbridge.fabric;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/** Minecraft 1.21.x implementation of the version seam (selected by the version build script). */
public final class FabricCompat {

    private FabricCompat() {}

    public static CommandDispatcher<CommandSourceStack> dispatcher(MinecraftServer server) {
        return server.getCommands().getDispatcher();
    }

    /** Absolute overworld day-time ticks. */
    static long dayTime(ServerLevel level) {
        return level.getDayTime();
    }
}