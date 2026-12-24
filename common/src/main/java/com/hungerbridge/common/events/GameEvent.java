package com.hungerbridge.common.events;

import com.google.gson.JsonObject;
import com.hungerbridge.common.stream.StreamEvent;

/**
 * One event of {@code GET /server/events}.
 *
 * @param fields the fields of its type, see ENDPOINTS.md
 */
public record GameEvent(long seq, long time, Type kind, JsonObject fields, long weight) implements StreamEvent {

    /** What can happen; the name on the wire is the lower-case name. */
    public enum Type {
        SERVER_STARTED,
        SERVER_STOPPING,
        PLAYER_JOIN,
        PLAYER_LEAVE,
        /** Needs {@code events.chat}. */
        PLAYER_CHAT,
        PLAYER_DEATH,
        PLAYER_ADVANCEMENT,
        TPS_ALERT,
        /** Needs {@code events.audit}. */
        COMMAND_EXECUTED,
        /** Needs {@code events.audit}. */
        PLAYER_ACTION;

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    @Override
    public String type() {
        return kind.wireName();
    }

    @Override
    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("seq", seq);
        o.addProperty("time", time);
        o.addProperty("type", type());
        fields.entrySet().forEach(e -> o.add(e.getKey(), e.getValue()));
        return o;
    }
}
