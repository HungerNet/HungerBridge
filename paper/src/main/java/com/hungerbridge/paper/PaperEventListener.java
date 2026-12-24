package com.hungerbridge.paper;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.events.GameEvents.LeaveReason;
import io.papermc.paper.advancement.AdvancementDisplay;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.server.ServerLoadEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bukkit events that HungerBridge passes on or acts on. On Folia they arrive on the threads of
 * several regions.
 */
final class PaperEventListener implements Listener {

    private final BridgeServer bridge;
    /** Players being disconnected because of a ban: their quit event only says "kicked". */
    private final Set<UUID> banned = ConcurrentHashMap.newKeySet();

    /** What {@link #kick} caused on this thread. */
    private static final ThreadLocal<List<PlayerKickEvent>> KICKS = new ThreadLocal<>();

    PaperEventListener(BridgeServer bridge) {
        this.bridge = bridge;
    }

    private static String plain(Component text) {
        return text == null ? null : PlainTextComponentSerializer.plainText().serialize(text);
    }

    @EventHandler
    public void onLoad(ServerLoadEvent event) {
        if (event.getType() == ServerLoadEvent.LoadType.STARTUP) bridge.minecraftStarted();
    }

    /** Bukkit's {@code /reload} re-creates plugins; re-read HungerBridge's config too. */
    @EventHandler
    public void onServerCommand(ServerCommandEvent event) {
        String command = event.getCommand().trim().toLowerCase(Locale.ROOT);
        if (command.equals("reload") || command.startsWith("reload ")) bridge.reloadConfig();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        banned.remove(event.getPlayer().getUniqueId());
        GameEvents.get().playerJoin(PaperPlayers.id(event.getPlayer()), Bukkit.getOnlinePlayers().size());
    }

    /**
     * Kicks a player, on the thread that owns them. {@link Player#kick} doesn't say whether that
     * worked, and the player is online until the next tick in any case. But it calls the event
     * before it returns. A plugin that cancels it may kick the player in its own way instead,
     * which is another event.
     *
     * @return false if a plugin kept the player
     */
    static boolean kick(Player player, Component reason) {
        List<PlayerKickEvent> events = new ArrayList<>();
        KICKS.set(events);
        try {
            player.kick(reason, PlayerKickEvent.Cause.KICK_COMMAND);
        } finally {
            KICKS.remove();
        }
        events.removeIf(event -> !event.getPlayer().equals(player));
        return events.isEmpty() || events.stream().anyMatch(event -> !event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        List<PlayerKickEvent> kicks = KICKS.get();
        if (kicks != null) kicks.add(event);
        if (event.isCancelled()) return;
        if (event.getCause() == PlayerKickEvent.Cause.BANNED || event.getCause() == PlayerKickEvent.Cause.IP_BANNED) {
            banned.add(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        boolean ban = banned.remove(player.getUniqueId());
        LeaveReason reason = switch (event.getReason()) {
            case DISCONNECTED -> LeaveReason.QUIT;
            case KICKED -> ban ? LeaveReason.BAN : LeaveReason.KICK;
            case TIMED_OUT -> LeaveReason.TIMEOUT;
            case ERRONEOUS_STATE -> LeaveReason.UNKNOWN;
        };
        long others = Bukkit.getOnlinePlayers().stream().filter(p -> !p.getUniqueId().equals(player.getUniqueId())).count();
        GameEvents.get().playerLeave(PaperPlayers.id(player), (int) others, reason);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        GameEvents.get().playerChat(PaperPlayers.id(event.getPlayer()), plain(event.message()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player killer = event.getPlayer().getKiller();
        GameEvents.get().playerDeath(PaperPlayers.id(event.getPlayer()), plain(event.deathMessage()), killer == null ? null : PaperPlayers.id(killer));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        AdvancementDisplay display = event.getAdvancement().getDisplay();
        if (display == null) return; // recipes
        GameEvents.get().playerAdvancement(PaperPlayers.id(event.getPlayer()), event.getAdvancement().getKey().toString(), plain(display.title()));
    }
}
