package com.hungerbridge.vanilla;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.CommandConstants;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.events.GameEvents.LeaveReason;
import com.hungerbridge.common.log.PlatformLogAppender;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.security.TokenManager;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

import java.nio.file.Path;
import java.util.function.Consumer;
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

    // --- game events: the loader calls these on the server thread ---------------------------------

    /**
     * An exception would reach the Minecraft code that called, in the middle of a player joining
     * or leaving: other mods decide what is in a death message or an advancement.
     */
    private void report(Consumer<GameEvents> event) {
        if (!isRunning()) return;
        try {
            event.accept(GameEvents.get());
        } catch (RuntimeException e) {
            log.warn("Could not report a game event: " + e);
        }
    }

    /** After {@code player} was added to the player list. */
    public void playerJoined(ServerPlayer player) {
        report(events -> events.playerJoin(id(player), online(player)));
    }

    /** Before {@code player} is removed from the player list. */
    public void playerLeft(ServerPlayer player, Connection connection) {
        report(events -> {
            DisconnectionDetails details = connection.getDisconnectionDetails();
            // Minecraft stores none when the client just closes the connection.
            LeaveReason reason = details == null ? LeaveReason.QUIT
                    : LeaveReason.of(details.reason().getContents() instanceof TranslatableContents text ? text.getKey() : null);
            events.playerLeave(id(player), online(player) - 1, reason);
        });
    }

    public void playerChatted(ServerPlayer player, String message) {
        report(events -> events.playerChat(id(player), message));
    }

    public void playerDied(ServerPlayer player) {
        report(events -> {
            Player killer = player.getLastHurtByPlayer();
            events.playerDeath(id(player), player.getCombatTracker().getDeathMessage().getString(), killer == null ? null : id(killer));
        });
    }

    /** {@code advancement} was just completed. Those that aren't shown to players (recipes) are left out. */
    public void advancementEarned(ServerPlayer player, AdvancementHolder advancement) {
        report(events -> {
            if (advancement.value().display().isEmpty()) return;
            String title = Advancement.name(advancement).getString(); // in square brackets
            if (title.startsWith("[") && title.endsWith("]")) title = title.substring(1, title.length() - 1);
            events.playerAdvancement(id(player), advancement.id().toString(), title);
        });
    }

    static PlayerId id(Player player) {
        return VanillaPlayers.id(player.nameAndId());
    }

    private static int online(ServerPlayer player) {
        return player.level().getServer().getPlayerList().getPlayerCount();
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
        bridge.minecraftStarted();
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
            bridge.minecraftStopping();
            bridge.stop();
            bridgeServer = null;
        }
        PlatformLogAppender.uninstall(logAppender);
        logAppender = null;
    }
}
