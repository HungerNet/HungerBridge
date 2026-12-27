package com.hungerbridge.common.http.v2;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.security.HiddenPlayers;
import com.hungerbridge.common.security.Permissions;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.List;

/**
 * GET /players/list → {@code count} (all online players, -1 if unavailable), {@code max} (server slots) and
 * {@code players} (names of those who are not hidden, capped at {@code players.max-list} from config.yaml).
 */
public final class PlayersListHandler extends ApiHandler {

    private final CommandExecutor executor;
    private final HiddenPlayers hidden;

    public PlayersListHandler(Config config, Logger logger, CommandExecutor executor, HiddenPlayers hidden) {
        super(config, logger, "/players/list", "GET", Permissions.PLAYERS_LIST);
        this.executor = executor;
        this.hidden = hidden;
    }

    @Override
    protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
        List<PlayerId> online = executor.onlinePlayers();
        HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "count", online == null ? -1 : online.size(), "max", executor.maxPlayers(),
                "players", names(ex, online, hidden, config)));
    }

    /** At most {@code players.max-list} names, without those that the token may not see. */
    static JsonArray names(HttpExchange ex, List<PlayerId> online, HiddenPlayers hidden, Config config) {
        JsonArray out = new JsonArray();
        boolean all = HttpUtil.checkAcl(ex, config, Permissions.PLAYERS_HIDDEN);
        if (online != null) online.stream().filter(p -> all || !hidden.contains(p.uuid())).limit(Math.max(0, config.getPlayersMaxList())).forEach(p -> out.add(p.name()));
        return out;
    }
}
