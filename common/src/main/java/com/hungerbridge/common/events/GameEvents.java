package com.hungerbridge.common.events;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.hungerbridge.common.AuditLogger;
import com.hungerbridge.common.events.GameEvent.Type;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.stream.EventLog;

/**
 * The game events of this JVM. One method per event type, so that every platform publishes the
 * same fields. All are safe on any thread, never block and touch no game state.
 */
public final class GameEvents extends EventLog<GameEvent> {

    /** Characters kept of a chat or death message and of a command. */
    static final int MAX_TEXT = 4 * 1024;

    private static final GameEvents INSTANCE = new GameEvents();

    private GameEvents() {}

    public static GameEvents get() {
        return INSTANCE;
    }

    public void serverStarted(String platform, String minecraftVersion) {
        JsonObject o = new JsonObject();
        o.addProperty("platform", platform);
        o.addProperty("minecraft_version", minecraftVersion);
        publish(Type.SERVER_STARTED, o);
    }

    /** @param reason {@code api} or {@code unknown} (console, an operator, a signal) */
    public void serverStopping(String reason) {
        JsonObject o = new JsonObject();
        o.addProperty("reason", reason);
        publish(Type.SERVER_STOPPING, o);
    }

    /** @param online players including this one */
    public void playerJoin(PlayerId player, int online) {
        JsonObject o = player(player);
        o.addProperty("online", online);
        publish(Type.PLAYER_JOIN, o);
    }

    /** Why a player left, by the lower-case name. {@code UNKNOWN}: a network or protocol error. */
    public enum LeaveReason {
        QUIT, KICK, BAN, TIMEOUT, UNKNOWN;

        /**
         * @param key translation key of Minecraft's disconnect text, {@code null} if it has none:
         *            then it is a text that someone wrote, so a kick
         */
        public static LeaveReason of(String key) {
            if (key == null) return KICK;
            if (key.startsWith("multiplayer.disconnect.banned")) return BAN;
            return switch (key) {
                case "disconnect.endOfStream", "disconnect.quitting", "multiplayer.disconnect.generic" -> QUIT;
                case "disconnect.timeout" -> TIMEOUT;
                case "disconnect.genericReason", "disconnect.packetError", "disconnect.overflow",
                     "multiplayer.disconnect.invalid_packet", "multiplayer.disconnect.server_shutdown" -> UNKNOWN;
                default -> KICK;
            };
        }
    }

    /** @param online players without this one */
    public void playerLeave(PlayerId player, int online, LeaveReason reason) {
        JsonObject o = player(player);
        o.addProperty("online", online);
        o.addProperty("reason", reason.name().toLowerCase(java.util.Locale.ROOT));
        publish(Type.PLAYER_LEAVE, o);
    }

    public void playerChat(PlayerId player, String message) {
        JsonObject o = player(player);
        o.addProperty("message", cut(message));
        publish(Type.PLAYER_CHAT, o);
    }

    /**
     * @param message plain text, {@code null} if there is none
     * @param killer  the player who did it, or {@code null}
     */
    public void playerDeath(PlayerId player, String message, PlayerId killer) {
        JsonObject o = player(player);
        o.add("message", message == null || message.isEmpty() ? JsonNull.INSTANCE : new JsonPrimitive(cut(message)));
        o.add("killer", killer == null ? JsonNull.INSTANCE : killer.toJson());
        publish(Type.PLAYER_DEATH, o);
    }

    /** @param advancement id, such as {@code minecraft:story/mine_stone} */
    public void playerAdvancement(PlayerId player, String advancement, String title) {
        JsonObject o = player(player);
        o.addProperty("advancement", advancement);
        o.addProperty("title", title);
        publish(Type.PLAYER_ADVANCEMENT, o);
    }

    void tpsAlert(boolean degraded, double tps1m, double threshold) {
        JsonObject o = new JsonObject();
        o.addProperty("state", degraded ? "degraded" : "recovered");
        o.addProperty("tps_1m", tps1m);
        o.addProperty("threshold", threshold);
        publish(Type.TPS_ALERT, o);
    }

    /** A command that a token is about to run. */
    public void commandExecuted(String tokenId, String command) {
        JsonObject o = new JsonObject();
        o.addProperty("token_id", tokenId);
        o.addProperty("command", cut(AuditLogger.redactCommand(command)));
        publish(Type.COMMAND_EXECUTED, o);
    }

    /**
     * A token changed something through {@code /players/*}.
     *
     * @param player {@code null} when it concerns no one player
     */
    public void playerAction(String tokenId, String action, PlayerId player, boolean changed) {
        JsonObject o = new JsonObject();
        o.addProperty("token_id", tokenId);
        o.addProperty("action", action);
        o.add("player", player == null ? JsonNull.INSTANCE : player.toJson());
        o.addProperty("changed", changed);
        publish(Type.PLAYER_ACTION, o);
    }

    private void publish(Type type, JsonObject fields) {
        long time = System.currentTimeMillis();
        long weight = fields.toString().length() + 64L;
        append(seq -> new GameEvent(seq, time, type, fields, weight));
    }

    private static JsonObject player(PlayerId player) {
        JsonObject o = new JsonObject();
        o.add("player", player.toJson());
        return o;
    }

    private static String cut(String text) {
        if (text == null) return "";
        if (text.length() <= MAX_TEXT) return text;
        int end = Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT;
        return text.substring(0, end) + "...";
    }
}
