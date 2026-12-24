package com.hungerbridge.vanilla;

import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.players.PlayerException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerInfo;
import com.hungerbridge.common.players.PlayerManager;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.players.UserCache;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserBanList;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Callable;

/** Player management on Fabric and NeoForge: what the vanilla commands do, on the server thread. */
final class VanillaPlayers implements PlayerManager {

    private final MinecraftServer server;

    VanillaPlayers(MinecraftServer server) {
        this.server = server;
    }

    static PlayerId id(NameAndId player) {
        return new PlayerId(player.name(), player.id());
    }

    private <T> T onServerThread(Callable<T> work) throws PlayerException, ServerTimeoutException {
        return PlayerManager.await(VanillaCommandExecutor.submit(server, work));
    }

    private List<PlayerId> userCache() {
        return UserCache.read(server.getFile("usercache.json"));
    }

    // --- on the server thread ---------------------------------------------------------------------

    private boolean offlineMode() {
        return !server.usesAuthentication();
    }

    private ServerPlayer requireOnline(PlayerQuery query, List<PlayerId> cached) throws PlayerException {
        ServerPlayer player = query.among(server.getPlayerList().getPlayers(), VanillaBridge::id);
        if (player != null && query.isUnsure(VanillaBridge.id(player), offlineMode())) {
            player = server.getPlayerList().getPlayer(resolve(query, cached, false).id());
        }
        if (player == null) throw PlayerException.notOnline(query);
        return player;
    }

    private NameAndId resolve(PlayerQuery query, List<PlayerId> cached, boolean allowNew) throws PlayerException {
        List<PlayerId> known = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) known.add(VanillaBridge.id(player));
        known.addAll(cached);
        for (UserBanListEntry entry : bans().getEntries()) if (entry.getUser() != null) known.add(id(entry.getUser()));
        known.addAll(whitelisted());
        PlayerId found = query.resolve(known, allowNew, offlineMode());
        return new NameAndId(found.uuid(), found.name() == null ? "" : found.name());
    }

    private UserBanList bans() {
        return server.getPlayerList().getBans();
    }

    private UserWhiteList whitelistFile() {
        return server.getPlayerList().getWhiteList();
    }

    private List<PlayerId> whitelisted() {
        List<PlayerId> players = new ArrayList<>();
        for (UserWhiteListEntry entry : whitelistFile().getEntries()) if (entry.getUser() != null) players.add(id(entry.getUser()));
        return players;
    }

    private static long epochSeconds(Date date) {
        return date == null ? 0L : date.getTime() / 1000L;
    }

    // --- PlayerManager ----------------------------------------------------------------------------

    @Override
    public PlayerInfo info(PlayerQuery query) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return onServerThread(() -> {
            NameAndId player = resolve(query, cached, false);
            UserBanListEntry entry = bans().get(player);
            PlayerInfo.Ban ban = entry == null ? null
                    : new PlayerInfo.Ban(entry.getReason(), entry.getSource(), epochSeconds(entry.getCreated()), epochSeconds(entry.getExpires()));
            return new PlayerInfo(id(player), server.getPlayerList().isOp(player), whitelistFile().isWhiteListed(player), ban,
                    live(server.getPlayerList().getPlayer(player.id())));
        });
    }

    private static PlayerInfo.Live live(ServerPlayer p) {
        if (p == null) return null;
        return new PlayerInfo.Live(p.gameMode().getName(), VanillaCommandExecutor.levelKey(p.level()), p.getX(), p.getY(), p.getZ(),
                p.getHealth(), p.getFoodData().getFoodLevel(), p.experienceLevel, p.connection.latency());
    }

    @Override
    public Change kick(PlayerQuery query, String reason) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return onServerThread(() -> {
            ServerPlayer player = requireOnline(query, cached);
            player.connection.disconnect(reason == null ? Component.translatable("multiplayer.disconnect.kicked") : Component.literal(reason));
            return new Change(VanillaBridge.id(player), true);
        });
    }

    @Override
    public Change ban(PlayerQuery query, String reason, long expires) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return onServerThread(() -> {
            NameAndId player = resolve(query, cached, true);
            UserBanListEntry existing = bans().get(player);
            if (existing == null) {
                bans().add(new UserBanListEntry(player, null, BAN_SOURCE, expires == 0L ? null : new Date(expires * 1000L), reason));
            }
            ServerPlayer online = server.getPlayerList().getPlayer(player.id());
            if (online != null) online.connection.disconnect(Component.translatable("multiplayer.disconnect.banned"));
            return new Change(id(player), existing == null, existing == null ? expires : epochSeconds(existing.getExpires()));
        });
    }

    @Override
    public Change pardon(PlayerQuery query) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return onServerThread(() -> {
            NameAndId player = resolve(query, cached, true);
            boolean banned = bans().get(player) != null;
            if (banned) bans().remove(player);
            return new Change(id(player), banned);
        });
    }

    @Override
    public Whitelist whitelist() throws ServerTimeoutException {
        try {
            return onServerThread(() -> new Whitelist(server.isUsingWhitelist(), whitelisted()));
        } catch (PlayerException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public Change whitelist(PlayerQuery query, boolean listed) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return onServerThread(() -> {
            NameAndId player = resolve(query, cached, true);
            boolean changed = whitelistFile().isWhiteListed(player) != listed;
            if (changed && listed) {
                whitelistFile().add(new UserWhiteListEntry(player));
            } else if (changed) {
                whitelistFile().remove(player);
                server.kickUnlistedPlayers(); // only if the whitelist is on and enforced
            }
            return new Change(id(player), changed);
        });
    }

    @Override
    public boolean enableWhitelist(boolean enabled) throws ServerTimeoutException {
        try {
            return onServerThread(() -> {
                if (server.isUsingWhitelist() == enabled) return false;
                server.setUsingWhitelist(enabled);
                if (enabled) server.kickUnlistedPlayers();
                return true;
            });
        } catch (PlayerException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public Change message(PlayerQuery query, String text) throws PlayerException, ServerTimeoutException {
        List<PlayerId> cached = userCache();
        return onServerThread(() -> {
            ServerPlayer player = requireOnline(query, cached);
            player.sendSystemMessage(Component.literal(text));
            return new Change(VanillaBridge.id(player), true);
        });
    }
}
