package com.hungerbridge.paper;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.players.PlayerException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerInfo;
import com.hungerbridge.common.players.PlayerManager;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.players.UserCache;
import com.hungerbridge.paper.scheduler.PlatformScheduler;
import io.papermc.paper.ban.BanListType;
import net.kyori.adventure.text.Component;
import org.bukkit.BanEntry;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.ban.ProfileBanList;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerKickEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Predicate;

/**
 * Player management on Paper, Purpur and Folia, with the results of the vanilla commands. The
 * ban list and the whitelist are server-wide state; a player is touched on the thread that owns
 * them, which on Folia is another one.
 */
final class PaperPlayers implements PlayerManager {

    private final PlatformScheduler scheduler;

    PaperPlayers(PlatformScheduler scheduler) {
        this.scheduler = scheduler;
    }

    static PlayerId id(Player player) {
        return new PlayerId(player.getName(), player.getUniqueId());
    }

    private <T> T global(Callable<T> work) throws PlayerException, ServerTimeoutException {
        return PlayerManager.await(scheduler.submitGlobal(work));
    }

    /** In the server's working directory, on every server type. */
    private static List<PlayerId> userCache() {
        return UserCache.read(Path.of("usercache.json"));
    }

    /** Safe on any thread: the view of online players is a concurrent one. */
    private static Player online(PlayerQuery query) {
        return query.among(Bukkit.getOnlinePlayers(), PaperPlayers::id);
    }

    private static Player online(UUID uuid) {
        return online(new PlayerQuery(null, uuid));
    }

    private static PlayerId resolve(PlayerQuery query, List<PlayerId> cached, boolean allowNew) throws PlayerException {
        List<PlayerId> known = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) known.add(id(player));
        known.addAll(cached);
        for (BanEntry<PlayerProfile> entry : bans().<BanEntry<PlayerProfile>>getEntries()) {
            PlayerProfile profile = entry.getBanTarget();
            if (profile != null && profile.getId() != null) known.add(new PlayerId(profile.getName(), profile.getId()));
        }
        known.addAll(whitelisted());
        return query.resolve(known, allowNew, offlineMode());
    }

    /** False behind a proxy that authenticates players, although the server itself doesn't. */
    private static boolean offlineMode() {
        return !Bukkit.getOnlineMode() && !Bukkit.getServerConfig().isProxyOnlineMode();
    }

    private static ProfileBanList bans() {
        return Bukkit.getBanList(BanListType.PROFILE);
    }

    private static PlayerProfile profile(PlayerId player) {
        return Bukkit.createProfile(player.uuid(), player.name() == null ? "" : player.name());
    }

    private static List<PlayerId> whitelisted() {
        List<PlayerId> players = new ArrayList<>();
        for (OfflinePlayer player : Bukkit.getWhitelistedPlayers()) players.add(new PlayerId(player.getName(), player.getUniqueId()));
        return players;
    }

    private static long epochSeconds(Date date) {
        return date == null ? 0L : date.getTime() / 1000L;
    }

    private void disconnect(Player player, Component text, PlayerKickEvent.Cause cause) {
        scheduler.runForPlayer(player, () -> player.kick(text, cause), () -> {});
    }

    /** What the server does after the whitelist got shorter or was turned on. Operators may stay, as they may join. */
    private void disconnectUnlisted() {
        if (!Bukkit.hasWhitelist() || !Bukkit.isWhitelistEnforced()) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!player.isWhitelisted() && !player.isOp()) {
                disconnect(player, Component.translatable("multiplayer.disconnect.not_whitelisted"), PlayerKickEvent.Cause.WHITELIST);
            }
        }
    }

    // --- PlayerManager ----------------------------------------------------------------------------

    @Override
    public PlayerInfo info(PlayerQuery query) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        PlayerInfo stored = global(() -> {
            PlayerId id = resolve(query, cached, false);
            OfflinePlayer player = Bukkit.getOfflinePlayer(id.uuid());
            BanEntry<PlayerProfile> entry = bans().getBanEntry(profile(id));
            PlayerInfo.Ban ban = entry == null ? null
                    : new PlayerInfo.Ban(entry.getReason(), entry.getSource(), epochSeconds(entry.getCreated()), epochSeconds(entry.getExpiration()));
            return new PlayerInfo(id, player.isOp(), player.isWhitelisted(), ban, null);
        });
        Player player = online(stored.id().uuid());
        if (player == null) return stored;
        try {
            PlayerInfo.Live live = PlayerManager.await(scheduler.submitForPlayer(player, () -> live(player), PlayerException.notOnline(query)));
            return new PlayerInfo(stored.id(), stored.op(), stored.whitelisted(), stored.ban(), live);
        } catch (PlayerException leftMeanwhile) {
            return stored;
        }
    }

    private static PlayerInfo.Live live(Player p) {
        var at = p.getLocation();
        return new PlayerInfo.Live(p.getGameMode().name().toLowerCase(Locale.ROOT), worldKey(p.getWorld()), at.getX(), at.getY(), at.getZ(),
                p.getHealth(), p.getFoodLevel(), p.getLevel(), p.getPing());
    }

    private static String worldKey(World world) {
        for (Map.Entry<String, World> e : PaperCommandExecutor.worldKeys().entrySet()) {
            if (e.getValue().equals(world)) return e.getKey();
        }
        return world.getName();
    }

    /** Runs {@code work} on an online player; it returns whether that changed anything. */
    private Change forOnline(PlayerQuery query, Predicate<Player> work) throws PlayerException, ServerTimeoutException {
        PlayerException gone = PlayerException.notOnline(query);
        Player match = online(query);
        if (match != null && query.isUnsure(id(match), offlineMode())) {
            List<PlayerId> cached = userCache();
            match = online(global(() -> resolve(query, cached, false)).uuid());
        }
        if (match == null) throw gone;
        Player player = match;
        return PlayerManager.await(scheduler.submitForPlayer(player, () -> new Change(id(player), work.test(player)), gone));
    }

    @Override
    public Change kick(PlayerQuery query, String reason) throws PlayerException, ServerTimeoutException {
        Component text = reason == null ? Component.translatable("multiplayer.disconnect.kicked") : Component.text(reason);
        return forOnline(query, player -> PaperEventListener.kick(player, text));
    }

    @Override
    public Change ban(PlayerQuery query, String reason, long expires) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return global(() -> {
            PlayerId player = resolve(query, cached, true);
            PlayerProfile profile = profile(player);
            BanEntry<PlayerProfile> existing = bans().getBanEntry(profile);
            if (existing == null) bans().addBan(profile, reason, expires == 0L ? null : new Date(expires * 1000L), BAN_SOURCE);
            Player online = online(player.uuid());
            if (online != null) disconnect(online, Component.translatable("multiplayer.disconnect.banned"), PlayerKickEvent.Cause.BANNED);
            return new Change(player, existing == null, existing == null ? expires : epochSeconds(existing.getExpiration()));
        });
    }

    @Override
    public Change pardon(PlayerQuery query) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return global(() -> {
            PlayerId player = resolve(query, cached, true);
            PlayerProfile profile = profile(player);
            boolean banned = bans().getBanEntry(profile) != null;
            if (banned) bans().pardon(profile);
            return new Change(player, banned);
        });
    }

    @Override
    public Whitelist whitelist() throws ServerTimeoutException {
        try {
            return global(() -> new Whitelist(Bukkit.hasWhitelist(), whitelisted()));
        } catch (PlayerException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public Change whitelist(PlayerQuery query, boolean listed) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return global(() -> {
            PlayerId player = resolve(query, cached, true);
            OfflinePlayer entry = offlinePlayer(player);
            boolean changed = entry.isWhitelisted() != listed;
            if (changed) {
                entry.setWhitelisted(listed);
                if (!listed) disconnectUnlisted();
            }
            return new Change(player, changed);
        });
    }

    /**
     * With its name where that is possible without asking Mojang: the whitelist file stores the
     * name this object has. In online mode, one that never joined is listed by UUID alone.
     */
    @SuppressWarnings("deprecation") // the lookup by name derives the UUID in offline mode
    private static OfflinePlayer offlinePlayer(PlayerId player) {
        if (player.name() != null) {
            OfflinePlayer byName = offlineMode() ? Bukkit.getOfflinePlayer(player.name()) : Bukkit.getOfflinePlayerIfCached(player.name());
            if (byName != null && byName.getUniqueId().equals(player.uuid())) return byName;
        }
        return Bukkit.getOfflinePlayer(player.uuid());
    }

    @Override
    public boolean enableWhitelist(boolean enabled) throws ServerTimeoutException {
        try {
            return global(() -> {
                if (Bukkit.hasWhitelist() == enabled) return false;
                Bukkit.setWhitelist(enabled);
                disconnectUnlisted();
                return true;
            });
        } catch (PlayerException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public Change message(PlayerQuery query, String text) throws PlayerException, ServerTimeoutException {
        return forOnline(query, player -> {
            player.sendMessage(Component.text(text));
            return true;
        });
    }
}
