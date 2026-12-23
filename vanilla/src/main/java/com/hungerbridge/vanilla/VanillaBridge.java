package com.hungerbridge.vanilla;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.CommandConstants;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.log.PlatformLogAppender;
import com.hungerbridge.common.security.TokenManager;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.nio.file.Path;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * HungerBridge on servers that run vanilla Minecraft code (Fabric, NeoForge): owns the
 * {@link BridgeServer} between server start and stop. The loader's entry point only decides
 * when to call it and supplies what differs per loader. All methods but the tick statistics
 * run on the server thread.
 */
public final class VanillaBridge {

    private final String platform;
    private final Logger log;
    private final ToLongFunction<ServerLevel> dayTime;
    private final VanillaCommandRegistrar commands;
    private final TickStats ticks = new TickStats();

    private volatile BridgeServer bridgeServer;
    private PlatformLogAppender logAppender;

    /**
     * @param platform the {@code platform} reported by {@code /server/meta}
     * @param dayTime  absolute day-time ticks of a level
     * @param origin   the {@code source} of a command source stack
     */
    public VanillaBridge(String platform, Logger log, ToLongFunction<ServerLevel> dayTime,
                         Function<CommandSourceStack, CommandSource> origin) {
        this.platform = platform;
        this.log = log;
        this.dayTime = dayTime;
        this.commands = new VanillaCommandRegistrar(() -> bridgeServer, origin);
    }

    public TickStats ticks() {
        return ticks;
    }

    public boolean isRunning() {
        return bridgeServer != null;
    }

    /** Registers {@code /hungerbridge} and {@code /hb}; may run before {@link #start}. */
    public void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        commands.register(dispatcher, CommandConstants.ROOT);
        commands.register(dispatcher, CommandConstants.ALIAS);
    }

    /** An exception here would stop the Minecraft server, so problems are only logged. */
    public void start(MinecraftServer server, Path configDir, String bridgeVersion) {
        logAppender = PlatformLogAppender.install("HungerBridgeLogAppender");
        TokenManager tokens = null;
        try {
            Config config = Config.load(configDir, log);
            tokens = new TokenManager(configDir, log);
            start(server, configDir, config, tokens, bridgeVersion);
        } catch (RuntimeException e) {
            log.error("The HTTP API is off: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            if (tokens != null) tokens.shutdown();
            PlatformLogAppender.uninstall(logAppender);
            logAppender = null;
        }
    }

    private void start(MinecraftServer server, Path configDir, Config config, TokenManager tokens, String bridgeVersion) {
        config.setTokenManager(tokens);
        config.setPlatform(platform);
        config.setMinecraftVersion(server.getServerVersion());
        config.setBridgeVersion(bridgeVersion);

        // halt(false) is what the vanilla /stop command uses; safe to call off-thread.
        BridgeServer bridge = new BridgeServer(configDir, config, log,
                new VanillaCommandExecutor(server, ticks, dayTime), () -> server.halt(false));
        bridge.start();
        bridgeServer = bridge;
        log.info("Enabled (" + platform + ", Minecraft " + config.getMinecraftVersion()
                + ", HungerBridge " + config.getVersion() + ")");
    }

    /** Re-reads the configuration files; does nothing while the bridge is not running. */
    public void reloadConfig() {
        BridgeServer bridge = bridgeServer;
        if (bridge != null) bridge.reloadConfig();
    }

    /** Safe to call more than once. */
    public void stop() {
        BridgeServer bridge = bridgeServer;
        if (bridge != null) {
            log.info("Disabling");
            bridge.stop();
            bridgeServer = null;
        }
        PlatformLogAppender.uninstall(logAppender);
        logAppender = null;
    }
}
