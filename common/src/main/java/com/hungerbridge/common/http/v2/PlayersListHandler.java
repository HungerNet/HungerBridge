package com.hungerbridge.common.http.v2;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.hungerbridge.common.CommandExecutor;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.security.Permissions;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.List;

/**
 * GET /players/list → {@code count} (all online players, -1 if unavailable), {@code max} (server slots) and
 * {@code players} (names, capped at {@code players.max-list} from config.yaml).
 */
public final class PlayersListHandler extends ApiHandler {

    private final CommandExecutor executor;

    public PlayersListHandler(Config config, Logger logger, CommandExecutor executor) {
        super(config, logger, "/players/list", "GET", Permissions.PLAYERS_LIST);
        this.executor = executor;
    }

    @Override
    protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
        List<String> names = executor.onlinePlayerNames();
        HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "count", names == null ? -1 : names.size(), "max", executor.maxPlayers(),
                "players", capped(names, config)));
    }

    /** At most {@code players.max-list} of the names. */
    static JsonArray capped(List<String> names, Config config) {
        JsonArray out = new JsonArray();
        if (names != null) names.stream().limit(Math.max(0, config.getPlayersMaxList())).forEach(out::add);
        return out;
    }
}
