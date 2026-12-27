package com.hungerbridge.common.http.v2;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.ServerTimeoutException;
import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.players.PlayerException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerInfo;
import com.hungerbridge.common.players.PlayerManager;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.security.HiddenPlayers;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.TokenManager;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * Player management under {@code /players/*}. {@code player} is a name (in any case) or a UUID.
 * Texts are plain text: nothing in them is parsed.
 */
public final class PlayerHandlers {

    /** Characters of a reason or a message, like a chat message. */
    static final int MAX_TEXT = 256;

    private PlayerHandlers() {}

    public static List<ApiHandler> all(Config config, Logger logger, PlayerManager players, HiddenPlayers hidden) {
        return List.of(
                new Info(config, logger, players, hidden),
                new Kick(config, logger, players),
                new Ban(config, logger, players),
                new Pardon(config, logger, players),
                new WhitelistGet(config, logger, players, hidden),
                new WhitelistChange(config, logger, players),
                new Message(config, logger, players),
                new HiddenGet(config, logger, players, hidden),
                new HiddenChange(config, logger, players, hidden));
    }

    private abstract static class PlayerHandler extends ApiHandler {
        protected final PlayerManager players;

        PlayerHandler(Config config, Logger logger, PlayerManager players, String path, String method, String permission) {
            super(config, logger, path, method, permission);
            this.players = players;
        }

        abstract void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException;

        @Override
        protected final void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            try {
                handle(ex, body);
            } catch (PlayerException e) {
                HttpUtil.error(ex, 404, e.code(), e.getMessage(), config);
            } catch (ServerTimeoutException e) {
                HttpUtil.error(ex, 504, "server_timeout", e.getMessage(), config, e.reason());
            }
        }

        static PlayerQuery query(String player, String uuid) throws HttpUtil.BadRequestException {
            if (player == null || player.isEmpty()) throw new HttpUtil.BadRequestException("Missing field: player");
            try {
                return PlayerQuery.parse(player, uuid);
            } catch (IllegalArgumentException e) {
                throw new HttpUtil.BadRequestException(e.getMessage());
            }
        }

        static PlayerQuery query(JsonObject body) throws HttpUtil.BadRequestException {
            return query(requireString(body, "player"), optString(body, "uuid", null));
        }

        /** {@code null} if missing. */
        static String text(JsonObject body, String field) throws HttpUtil.BadRequestException {
            String text = optString(body, field, null);
            if (text == null) return null;
            if (text.isBlank() || text.length() > MAX_TEXT || text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n')) {
                throw new HttpUtil.BadRequestException("Field '" + field + "' must be 1-" + MAX_TEXT + " characters without control characters other than newlines");
            }
            return text;
        }

        /** The audit log has to say who it was: the request may name someone else as well, or an old name. */
        static void audit(HttpExchange ex, PlayerId player) {
            if (player.name() != null) RequestState.of(ex).note("player", player.name());
            RequestState.of(ex).note("uuid", player.uuid().toString());
        }

        /** Tells the event stream and the audit log, and starts the response. */
        JsonObject changed(HttpExchange ex, String action, PlayerId player, boolean changed) {
            GameEvents.get().playerAction(HttpUtil.authTokenId(ex), action, player, changed);
            if (player != null) audit(ex, player);
            RequestState.of(ex).note("changed", Boolean.toString(changed));
            JsonObject resp = Json.obj("ok", true, "changed", changed);
            if (player != null) resp.add("player", player.toJson());
            return resp;
        }
    }

    /** GET /players/info?player= → who that is, and position, health and so on while online (null otherwise).
     * The position needs {@code players.info}, the rest {@code players.info.basic}. */
    static final class Info extends PlayerHandler {
        private final HiddenPlayers hidden;

        Info(Config config, Logger logger, PlayerManager players, HiddenPlayers hidden) {
            super(config, logger, players, "/players/info", "GET", Permissions.PLAYERS_INFO_BASIC);
            this.hidden = hidden;
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            PlayerQuery query = query(queryParameter(ex, "player"), null);
            PlayerInfo info = players.info(query);
            // The same answer as for somebody this server doesn't know.
            if (hidden.contains(info.id().uuid()) && !HttpUtil.checkAcl(ex, config, Permissions.PLAYERS_HIDDEN)) throw PlayerException.notFound(query);
            boolean where = HttpUtil.checkAcl(ex, config, Permissions.PLAYERS_INFO);
            audit(ex, info.id());
            JsonObject resp = Json.obj("ok", true);
            info.id().toJson().entrySet().forEach(e -> resp.add(e.getKey(), e.getValue()));
            PlayerInfo.Live live = info.live();
            resp.addProperty("online", live != null);
            resp.addProperty("op", info.op());
            resp.addProperty("whitelisted", info.whitelisted());
            PlayerInfo.Ban ban = info.ban();
            resp.add("ban", ban == null ? JsonNull.INSTANCE
                    : Json.obj("reason", ban.reason(), "source", ban.source(), "created", ban.created(), "expires", ban.expires()));
            resp.addProperty("gamemode", live == null ? null : live.gamemode());
            resp.addProperty("world", live == null || !where ? null : live.world());
            resp.addProperty("x", live == null || !where ? null : live.x());
            resp.addProperty("y", live == null || !where ? null : live.y());
            resp.addProperty("z", live == null || !where ? null : live.z());
            resp.addProperty("health", live == null ? null : live.health());
            resp.addProperty("food", live == null ? null : live.food());
            resp.addProperty("level", live == null ? null : live.level());
            resp.addProperty("ping_ms", live == null ? null : live.pingMs());
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** POST /players/kick {@code {player, reason?}}. */
    static final class Kick extends PlayerHandler {
        Kick(Config config, Logger logger, PlayerManager players) {
            super(config, logger, players, "/players/kick", "POST", Permissions.PLAYERS_KICK);
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            PlayerManager.Change change = players.kick(query(body), text(body, "reason"));
            HttpUtil.writeJson(ex, 200, changed(ex, "kick", change.player(), change.changed()));
        }
    }

    /** POST /players/ban {@code {player, uuid?, reason?, duration_seconds?}} → {@code expires} of the ban, 0 = never. */
    static final class Ban extends PlayerHandler {
        Ban(Config config, Logger logger, PlayerManager players) {
            super(config, logger, players, "/players/ban", "POST", Permissions.PLAYERS_BAN);
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            PlayerQuery player = query(body);
            String reason = text(body, "reason");
            long duration = optLong(body, "duration_seconds", 0L);
            if (body.has("duration_seconds") && (duration <= 0L || duration > TokenManager.MAX_EXPIRY_SECONDS)) {
                throw new HttpUtil.BadRequestException("Field 'duration_seconds' must be 1-" + TokenManager.MAX_EXPIRY_SECONDS + ". Leave it out for a permanent ban");
            }
            PlayerManager.Change change = players.ban(player, reason, duration == 0L ? 0L : Instant.now().getEpochSecond() + duration);
            JsonObject resp = changed(ex, "ban", change.player(), change.changed());
            resp.addProperty("expires", change.expires());
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** POST /players/pardon {@code {player}}. */
    static final class Pardon extends PlayerHandler {
        Pardon(Config config, Logger logger, PlayerManager players) {
            super(config, logger, players, "/players/pardon", "POST", Permissions.PLAYERS_BAN);
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            PlayerManager.Change change = players.pardon(query(body));
            HttpUtil.writeJson(ex, 200, changed(ex, "pardon", change.player(), change.changed()));
        }
    }

    /** GET /players/whitelist → {@code enabled} and every player on it. */
    static final class WhitelistGet extends PlayerHandler {
        private final HiddenPlayers hidden;

        WhitelistGet(Config config, Logger logger, PlayerManager players, HiddenPlayers hidden) {
            super(config, logger, players, "/players/whitelist", "GET", Permissions.PLAYERS_WHITELIST_READ);
            this.hidden = hidden;
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, ServerTimeoutException {
            PlayerManager.Whitelist whitelist = players.whitelist();
            JsonArray list = new JsonArray();
            boolean all = HttpUtil.checkAcl(ex, config, Permissions.PLAYERS_HIDDEN);
            whitelist.players().stream().filter(p -> all || !hidden.contains(p.uuid())).forEach(p -> list.add(p.toJson()));
            JsonObject resp = Json.obj("ok", true, "enabled", whitelist.enabled());
            resp.add("players", list);
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** POST /players/whitelist {@code {action: add|remove|on|off, player?, uuid?}}. */
    static final class WhitelistChange extends PlayerHandler {
        WhitelistChange(Config config, Logger logger, PlayerManager players) {
            super(config, logger, players, "/players/whitelist", "POST", Permissions.PLAYERS_WHITELIST);
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            String action = requireString(body, "action");
            JsonObject resp = switch (action) {
                case "add", "remove" -> {
                    PlayerManager.Change change = players.whitelist(query(body), action.equals("add"));
                    yield changed(ex, "whitelist_" + action, change.player(), change.changed());
                }
                case "on", "off" -> changed(ex, "whitelist_" + action, null, players.enableWhitelist(action.equals("on")));
                default -> throw new HttpUtil.BadRequestException("Field 'action' must be add, remove, on or off");
            };
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** POST /players/message {@code {player, message}}: shown to that player only. */
    static final class Message extends PlayerHandler {
        Message(Config config, Logger logger, PlayerManager players) {
            super(config, logger, players, "/players/message", "POST", Permissions.PLAYERS_MESSAGE);
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            PlayerQuery player = query(body);
            String message = text(body, "message");
            if (message == null) throw new HttpUtil.BadRequestException("Missing field: message");
            PlayerManager.Change change = players.message(player, message);
            HttpUtil.writeJson(ex, 200, changed(ex, "message", change.player(), change.changed()));
        }
    }

    /** GET /players/hidden → the players whom other tokens don't see. */
    static final class HiddenGet extends PlayerHandler {
        private final HiddenPlayers hidden;

        HiddenGet(Config config, Logger logger, PlayerManager players, HiddenPlayers hidden) {
            super(config, logger, players, "/players/hidden", "GET", Permissions.PLAYERS_HIDDEN);
            this.hidden = hidden;
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException {
            JsonArray list = new JsonArray();
            hidden.all().forEach(p -> list.add(p.toJson()));
            HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "players", list));
        }
    }

    /** POST /players/hidden {@code {player, uuid?, hidden}}. With a UUID the server need not know the player. */
    static final class HiddenChange extends PlayerHandler {
        private final HiddenPlayers hidden;

        HiddenChange(Config config, Logger logger, PlayerManager players, HiddenPlayers hidden) {
            super(config, logger, players, "/players/hidden", "POST", Permissions.PLAYERS_HIDE);
            this.hidden = hidden;
        }

        @Override
        void handle(HttpExchange ex, JsonObject body) throws IOException, PlayerException, ServerTimeoutException {
            PlayerQuery query = query(body);
            if (!body.has("hidden")) throw new HttpUtil.BadRequestException("Missing field: hidden");
            boolean hide = optBoolean(body, "hidden", true);
            PlayerId player = query.uuid() != null ? new PlayerId(query.name(), query.uuid()) : players.info(query).id();
            boolean changed = hidden.set(player, hide);
            HttpUtil.writeJson(ex, 200, changed(ex, hide ? "hide" : "show", player, changed));
        }
    }
}
