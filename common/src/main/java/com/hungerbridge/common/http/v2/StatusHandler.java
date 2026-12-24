package com.hungerbridge.common.http.v2;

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
import java.lang.management.ManagementFactory;
import java.util.List;

/**
 * GET /server/status — what a dashboard shows, in one request: performance, players, memory and
 * uptime. The fields mean what they mean in {@code /world/tps}, {@code /world/mspt},
 * {@code /players/list}, {@code /system/memory} and {@code /system/uptime}.
 */
public final class StatusHandler extends ApiHandler {

    private static final List<String> MEMORY =
            List.of("heap_used_bytes", "heap_committed_bytes", "heap_max_bytes", "process_used_bytes");

    private final CommandExecutor executor;

    public StatusHandler(Config config, Logger logger, CommandExecutor executor) {
        super(config, logger, "/server/status", "GET", Permissions.SERVER_STATUS);
        this.executor = executor;
    }

    @Override
    protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
        CommandExecutor.Performance p = executor.performance();
        List<String> names = executor.onlinePlayerNames();
        JsonObject resp = Json.obj("ok", true,
                "tps", p.tps(), "tps_1m", p.tps1m(), "tps_5m", p.tps5m(), "tps_15m", p.tps15m(), "mspt", p.mspt(),
                "players_online", names == null ? -1 : names.size(), "players_max", executor.maxPlayers());
        resp.add("players", PlayersListHandler.capped(names, config));
        JsonObject memory = SystemHandlers.Memory.usage();
        for (String field : MEMORY) resp.add(field, memory.get(field));
        resp.addProperty("uptime_ms", ManagementFactory.getRuntimeMXBean().getUptime());
        HttpUtil.writeJson(ex, 200, resp);
    }
}
