package com.hungerbridge.neoforge;

import com.hungerbridge.common.Logger;
import com.hungerbridge.common.log.BridgeLogger;
import com.hungerbridge.vanilla.VanillaBridge;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.OnDatapackSyncEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.AdvancementEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.lang.reflect.Method;
import java.util.function.ToLongFunction;

/**
 * NeoForge entry point (dedicated servers only). Everything comes from NeoForge events, so
 * there are no mixins. Compiled against the oldest supported NeoForge; the classes used here
 * are the same on every supported version.
 */
@Mod(value = HungerBridgeNeoForge.MOD_ID, dist = Dist.DEDICATED_SERVER)
public final class HungerBridgeNeoForge {

    static final String MOD_ID = "hungerbridge_neoforge";

    /** NeoForge's console layout has a logger column, so the logger name is not repeated in the message. */
    private static final Logger LOG = new BridgeLogger(false);

    private final VanillaBridge bridge = new VanillaBridge("neoforge", LOG, dayTime(), stack -> stack.source);
    private final String version;
    private long tickStartNanos;

    public HungerBridgeNeoForge(ModContainer container) {
        version = container.getModInfo().getVersion().toString();
        IEventBus events = NeoForge.EVENT_BUS;
        // Fired whenever Minecraft builds its command tree: at startup and on every /reload.
        events.addListener(RegisterCommandsEvent.class, event -> bridge.registerCommands(event.getDispatcher()));
        events.addListener(ServerStartedEvent.class, event ->
                bridge.start(event.getServer(), FMLPaths.CONFIGDIR.get().resolve("HungerBridge"), version));
        events.addListener(ServerTickEvent.Pre.class, event -> tickStartNanos = System.nanoTime());
        events.addListener(ServerTickEvent.Post.class, event -> bridge.ticks().record(System.nanoTime() - tickStartNanos));
        // LOWEST: after other mods had their chance to change or cancel the event.
        events.addListener(EventPriority.LOWEST, PlayerEvent.PlayerLoggedInEvent.class, event -> {
            if (event.getEntity() instanceof ServerPlayer player) bridge.playerJoined(player);
        });
        events.addListener(EventPriority.LOWEST, PlayerEvent.PlayerLoggedOutEvent.class, event -> {
            if (event.getEntity() instanceof ServerPlayer player) bridge.playerLeft(player, player.connection.getConnection());
        });
        events.addListener(EventPriority.LOWEST, ServerChatEvent.class, event -> bridge.playerChatted(event.getPlayer(), event.getRawText()));
        events.addListener(EventPriority.LOWEST, LivingDeathEvent.class, event -> {
            if (event.getEntity() instanceof ServerPlayer player) bridge.playerDied(player);
        });
        events.addListener(EventPriority.LOWEST, AdvancementEvent.AdvancementEarnEvent.class, event -> {
            if (event.getEntity() instanceof ServerPlayer player) bridge.advancementEarned(player, event.getAdvancement());
        });
        events.addListener(OnDatapackSyncEvent.class, this::onDatapackSync);
        events.addListener(ServerStoppingEvent.class, event -> bridge.stop());
        // A crashed server skips ServerStoppingEvent; without this its HTTP threads would live on.
        events.addListener(ServerStoppedEvent.class, event -> bridge.stop());
        LOG.info("Loaded; the HTTP API starts with the server");
    }

    /** Sent to one player on join, and to nobody in particular ({@code null}) after /reload. */
    private void onDatapackSync(OnDatapackSyncEvent event) {
        if (event.getPlayer() != null || !bridge.isRunning()) return;
        bridge.reloadConfig();
        LOG.info("Reloaded configuration");
    }

    /** Absolute overworld day-time ticks: 26.1 replaced the level day-time counter with world clocks. */
    private static ToLongFunction<ServerLevel> dayTime() {
        Method clock;
        try {
            clock = ServerLevel.class.getMethod("getOverworldClockTime");
        } catch (NoSuchMethodException e) {
            return level -> level.getDayTime();   // 1.21.11
        }
        return level -> {
            try {
                return (long) clock.invoke(level);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot read the overworld clock", e);
            }
        };
    }
}
