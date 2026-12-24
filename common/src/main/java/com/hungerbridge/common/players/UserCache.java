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
 * Minecraft's {@code usercache.json}: names and UUIDs of players who joined. Read from the file
 * on every loader, because the server's own lookup asks Mojang about a name it doesn't have.
 */
public final class UserCache {

    private static final int ATTEMPTS = 4;
    private static final long PAUSE_MS = 25L;

    private UserCache() {}

    /**
     * The players in the file, the last one to use a name first. None if it is missing or
     * damaged; one that Minecraft is just writing is read again, so don't call this on the
     * server thread.
     */
    public static List<PlayerId> read(Path file) {
        for (int attempt = 1; Files.isReadable(file); attempt++) {
            try {
                return parse(Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException e) {
                if (attempt == ATTEMPTS) break; // damaged: the ban list and whitelist have to do
            }
            try {
                Thread.sleep(PAUSE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return List.of();
    }

    private static List<PlayerId> parse(String json) {
        List<JsonObject> entries = new ArrayList<>();
        JsonParser.parseString(json).getAsJsonArray().forEach(e -> entries.add(e.getAsJsonObject()));
        // yyyy-MM-dd HH:mm:ss, a month after the player last joined: sorts as text.
        entries.sort(Comparator.comparing((JsonObject e) -> e.get("expiresOn").getAsString()).reversed());
        List<PlayerId> players = new ArrayList<>();
        for (JsonObject entry : entries) players.add(new PlayerId(entry.get("name").getAsString(), UUID.fromString(entry.get("uuid").getAsString())));
        return players;
    }
}
