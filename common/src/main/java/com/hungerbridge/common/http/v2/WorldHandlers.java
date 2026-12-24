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
import java.util.List;
import java.util.Map;

/** Read-only {@code /world/*} endpoints. */
public final class WorldHandlers {

    private WorldHandlers() {}

    public static List<ApiHandler> all(Config config, Logger logger, CommandExecutor executor) {
        return List.of(
                new Tps(config, logger, executor),
                new Mspt(config, logger, executor),
                new Time(config, logger, executor),
                new Weather(config, logger, executor),
                new Counts(config, logger, executor, "/world/chunks", Permissions.WORLD_CHUNKS, true),
                new Counts(config, logger, executor, "/world/entities", Permissions.WORLD_ENTITIES, false));
    }

    /** GET /world/tps → tps (instant), tps_1m, tps_5m, tps_15m; -1 when unavailable. */
    public static final class Tps extends ApiHandler {
        private final CommandExecutor executor;

        public Tps(Config config, Logger logger, CommandExecutor executor) {
            super(config, logger, "/world/tps", "GET", Permissions.WORLD_TPS);
            this.executor = executor;
        }

        @Override
        protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            CommandExecutor.Performance p = executor.performance();
            HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "tps", p.tps(), "tps_1m", p.tps1m(), "tps_5m", p.tps5m(), "tps_15m", p.tps15m()));
        }
    }

    /** GET /world/mspt → average milliseconds per tick (-1 when unavailable). */
    public static final class Mspt extends ApiHandler {
        private final CommandExecutor executor;

        public Mspt(Config config, Logger logger, CommandExecutor executor) {
            super(config, logger, "/world/mspt", "GET", Permissions.WORLD_MSPT);
            this.executor = executor;
        }

        @Override
        protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "mspt", executor.performance().mspt()));
        }
    }

    /**
     * GET /world/time → overworld time: {@code time} (tick of day, 0–23999),
     * {@code full_time} (absolute day-time ticks), {@code day} and {@code server_time}
     * (wall clock, epoch seconds). Values are -1 when unavailable.
     */
    public static final class Time extends ApiHandler {
        private final CommandExecutor executor;

        public Time(Config config, Logger logger, CommandExecutor executor) {
            super(config, logger, "/world/time", "GET", Permissions.WORLD_TIME);
            this.executor = executor;
        }

        @Override
        protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            long full = executor.worldFullTime();
            long time = full < 0 ? -1L : Math.floorMod(full, 24000L);
            long day = full < 0 ? -1L : Math.floorDiv(full, 24000L);
            HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "time", time, "full_time", full, "day", day,
                    "server_time", System.currentTimeMillis() / 1000L));
        }
    }

    /** GET /world/weather → {@code clear}, {@code rain} or {@code thunder} (overworld); {@code unknown} when unavailable. */
    public static final class Weather extends ApiHandler {
        private final CommandExecutor executor;

        public Weather(Config config, Logger logger, CommandExecutor executor) {
            super(config, logger, "/world/weather", "GET", Permissions.WORLD_WEATHER);
            this.executor = executor;
        }

        @Override
        protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            String weather = executor.weather();
            HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "weather", weather == null ? "unknown" : weather));
        }
    }

    /**
     * GET /world/chunks and /world/entities → {@code total} plus every world: the three
     * vanilla dimensions ({@code world}, {@code world_nether}, {@code world_the_end}, 0 if the
     * server doesn't have one) and others by name. Worlds that could not be sampled report -1
     * and are excluded from the total, which is -1 if none could.
     */
    public static final class Counts extends ApiHandler {
        private final CommandExecutor executor;
        private final boolean chunks;

        Counts(Config config, Logger logger, CommandExecutor executor, String path, String permission, boolean chunks) {
            super(config, logger, path, "GET", permission);
            this.executor = executor;
            this.chunks = chunks;
        }

        @Override
        protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            Map<String, Integer> counts = chunks ? executor.chunkCounts() : executor.entityCounts();
            JsonObject resp = Json.obj("ok", true, "total", -1);
            for (String world : List.of("world", "world_nether", "world_the_end")) resp.addProperty(world, counts == null ? -1 : 0);
            if (counts != null) {
                counts.forEach((world, count) -> {
                    // A world can have any name, but not take the place of these.
                    if (!world.equals("ok") && !world.equals("total")) resp.addProperty(world, count);
                });
                List<Integer> sampled = counts.values().stream().filter(n -> n >= 0).toList();
                if (!sampled.isEmpty()) resp.addProperty("total", sampled.stream().mapToInt(Integer::intValue).sum());
            }
            HttpUtil.writeJson(ex, 200, resp);
        }
    }
}
