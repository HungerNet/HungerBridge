package com.hungerbridge.fabric;

import com.hungerbridge.common.Logger;
import com.hungerbridge.common.log.BridgeLogger;
import com.hungerbridge.fabric.mixin.CommandSourceStackAccessor;
import com.hungerbridge.vanilla.VanillaBridge;
import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;

/**
 * Fabric entry point. Lifecycle hooks come from {@code MinecraftServerMixin} so the mod
 * has no dependency on Fabric API (only Fabric Loader).
 */
public final class HungerBridgeFabric implements DedicatedServerModInitializer {

    /** Fabric's (vanilla) console layout has no logger column, so the logger name is written into the message. */
    private static final Logger LOG = new BridgeLogger(true);

    private static final VanillaBridge BRIDGE = new VanillaBridge("fabric", LOG, FabricCompat::dayTime,
            stack -> ((CommandSourceStackAccessor) stack).hungerbridge$source());

    @Override
    public void onInitializeServer() {
        LOG.info("Loaded; the HTTP API starts with the server");
    }

    /** For the mixins that report game events. */
    public static VanillaBridge bridge() {
        return BRIDGE;
    }

    /** Called by the mixin around {@code MinecraftServer#tickChildren}. */
    public static void recordTick(long nanos) {
        BRIDGE.ticks().record(nanos);
    }

    /** Called by the mixin on the first server tick. */
    public static void onServerStarted(MinecraftServer server) {
        String version = FabricLoader.getInstance().getModContainer("hungerbridge")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
        BRIDGE.start(server, server.getFile("config").resolve("HungerBridge"), version);
        // No data-pack reload is needed for clients to see /hb: this runs at the head of the
        // first tick, before any player has joined, and players receive the command tree on join.
        registerCommands(server);
    }

    private static void registerCommands(MinecraftServer server) {
        var dispatcher = FabricCompat.dispatcher(server);
        if (dispatcher == null) {
            throw new IllegalStateException("HungerBridge command dispatcher was not initialized");
        }
        registerCapturedCommands(dispatcher);
    }

    public static void registerCapturedCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        BRIDGE.registerCommands(dispatcher);
    }

    /** Called by the mixin when the server stops. */
    public static void onServerStopping() {
        BRIDGE.stop();
    }

    /** Called by the mixin after /reload rebuilt the command dispatcher. */
    public static void onServerReload(MinecraftServer server) {
        if (!BRIDGE.isRunning() || server == null) return;
        BRIDGE.reloadConfig();
        try {
            registerCommands(server);
            LOG.info("Reloaded configuration and re-registered commands");
        } catch (RuntimeException e) {
            LOG.warn("Could not re-register /hb after /reload: " + e.getMessage());
        }
    }
}
