package com.hungerbridge.common.testing;

import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.players.PlayerException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerInfo;
import com.hungerbridge.common.players.PlayerManager;
import com.hungerbridge.common.players.PlayerQuery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/** A server in offline mode with ban list and whitelist in memory. */
public class FakePlayers implements PlayerManager {

    /** Who is online. */
    public final List<PlayerId> online = new CopyOnWriteArrayList<>();
    /** {@code <name>: <text>} of every message, and {@code <name> kicked: <reason>} of every kick. */
    public final List<String> received = new CopyOnWriteArrayList<>();
    /** Every call fails with this if it is set. */
    public volatile ServerTimeoutException timeout;

    private final Map<PlayerId, PlayerInfo.Ban> bans = new LinkedHashMap<>();
    private final Set<PlayerId> whitelist = new LinkedHashSet<>();
    private boolean whitelistOn;

    private PlayerId online(PlayerQuery query) throws PlayerException {
        PlayerId player = query.among(online, id -> id);
        if (player != null && query.isUnsure(player, true)) player = resolve(query, false);
        if (player == null || !online.contains(player)) throw PlayerException.notOnline(query);
        return player;
    }

    private PlayerId resolve(PlayerQuery query, boolean allowNew) throws PlayerException {
        List<PlayerId> known = new ArrayList<>(online);
        known.addAll(bans.keySet());
        known.addAll(whitelist);
        return query.resolve(known, allowNew, true);
    }

    private void check() throws ServerTimeoutException {
        if (timeout != null) throw timeout;
    }

    @Override
    public synchronized PlayerInfo info(PlayerQuery query) throws PlayerException, ServerTimeoutException {
        check();
        PlayerId id = resolve(query, false);
        return new PlayerInfo(id, false, whitelist.contains(id), bans.get(id), !online.contains(id) ? null
                : new PlayerInfo.Live("survival", "world", 1.5, 64.0, -2.5, 20.0, 18, 3, 42));
    }

    @Override
    public synchronized Change kick(PlayerQuery query, String reason) throws PlayerException, ServerTimeoutException {
        check();
        PlayerId id = online(query);
        online.remove(id);
        received.add(id.name() + " kicked: " + reason);
        return new Change(id, true);
    }

    @Override
    public synchronized Change ban(PlayerQuery query, String reason, long expires) throws PlayerException, ServerTimeoutException {
        check();
        PlayerId id = resolve(query, true);
        PlayerInfo.Ban existing = bans.putIfAbsent(id, new PlayerInfo.Ban(reason == null ? "Banned by an operator." : reason, BAN_SOURCE, Instant.now().getEpochSecond(), expires));
        online.remove(id);
        return new Change(id, existing == null, existing == null ? expires : existing.expires());
    }

    @Override
    public synchronized Change pardon(PlayerQuery query) throws PlayerException, ServerTimeoutException {
        check();
        PlayerId id = resolve(query, true);
        return new Change(id, bans.remove(id) != null);
    }

    @Override
    public synchronized Whitelist whitelist() throws ServerTimeoutException {
        check();
        return new Whitelist(whitelistOn, List.copyOf(whitelist));
    }

    @Override
    public synchronized Change whitelist(PlayerQuery query, boolean listed) throws PlayerException, ServerTimeoutException {
        check();
        PlayerId id = resolve(query, true);
        return new Change(id, listed ? whitelist.add(id) : whitelist.remove(id));
    }

    @Override
    public synchronized boolean enableWhitelist(boolean enabled) throws ServerTimeoutException {
        check();
        boolean changed = whitelistOn != enabled;
        whitelistOn = enabled;
        return changed;
    }

    @Override
    public synchronized Change message(PlayerQuery query, String text) throws PlayerException, ServerTimeoutException {
        check();
        PlayerId id = online(query);
        received.add(id.name() + ": " + text);
        return new Change(id, true);
    }
}
