package com.hungerbridge.common.players;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Minecraft's {@code usercache.json}: names and UUIDs of players who joined, the last one to use
 * a name first. Read from the file on every loader, because the server's own lookup asks Mojang about a name it
 * doesn't have.
 */
public final class UserCache {

    private final List<PlayerId> players = new ArrayList<>();

    /** Empty if the file is missing or unreadable. */
    public static UserCache read(Path file) {
        UserCache cache = new UserCache();
        if (!Files.isReadable(file)) return cache;
        try {
            List<JsonObject> entries = new ArrayList<>();
            JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonArray().forEach(e -> entries.add(e.getAsJsonObject()));
            // yyyy-MM-dd HH:mm:ss, a month after the player last joined: sorts as text.
            entries.sort(Comparator.comparing((JsonObject e) -> e.get("expiresOn").getAsString()).reversed());
            for (JsonObject entry : entries) {
                cache.players.add(new PlayerId(entry.get("name").getAsString(), UUID.fromString(entry.get("uuid").getAsString())));
            }
        } catch (IOException | RuntimeException e) {
            // Minecraft may be writing the file, or it is damaged: then the ban list and whitelist have to do.
        }
        return cache;
    }

    PlayerId find(PlayerQuery query) {
        for (PlayerId id : players) {
            if (query.matches(id)) return id;
        }
        return null;
    }
}
