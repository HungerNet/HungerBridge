package com.hungerbridge.common.players;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.UUID;

/** @param name {@code null} if the server knows only the UUID */
public record PlayerId(String name, UUID uuid) {

    public PlayerId {
        if (name != null && name.isBlank()) name = null;
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.add("name", name == null ? JsonNull.INSTANCE : new JsonPrimitive(name));
        o.addProperty("uuid", uuid.toString());
        return o;
    }
}
