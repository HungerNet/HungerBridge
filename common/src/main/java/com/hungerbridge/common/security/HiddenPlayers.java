package com.hungerbridge.common.security;

import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.players.PlayerId;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code hidden.json}: the players whom the API doesn't name, unless a token has
 * {@link Permissions#PLAYERS_HIDDEN}. By UUID, so that another name changes nothing.
 */
public final class HiddenPlayers {

    /** Each takes memory; far more than play on one server. */
    static final int MAX = 100_000;

    private final JsonFile<String> file;
    /** To the name, which is empty if nobody said it. */
    private final Map<UUID, String> players = new ConcurrentHashMap<>();

    public HiddenPlayers(Path configDir, Logger logger) {
        this.file = new JsonFile<>(configDir.resolve("storage").resolve("hidden.json"), new TypeToken<>() {}, logger);
        file.read().forEach((uuid, name) -> {
            try {
                players.put(UUID.fromString(uuid), name);
            } catch (IllegalArgumentException e) {
                if (logger != null) logger.warn("hidden.json: '" + uuid + "' is not a UUID, so it hides nobody");
            }
        });
    }

    public boolean contains(UUID player) {
        return players.containsKey(player);
    }

    public List<PlayerId> all() {
        return players.entrySet().stream().map(e -> new PlayerId(e.getValue(), e.getKey()))
                .sorted(java.util.Comparator.comparing(p -> p.name() == null ? "" : p.name(), String.CASE_INSENSITIVE_ORDER)).toList();
    }

    /**
     * Returns whether that changed anything.
     *
     * @throws IllegalStateException nothing changed, because it can't be saved
     */
    public synchronized boolean set(PlayerId player, boolean hidden) {
        String name = player.name() == null ? "" : player.name();
        String before = players.get(player.uuid());
        if (hidden ? before != null && (name.isEmpty() || name.equals(before)) : before == null) return false;
        if (hidden && before == null && players.size() >= MAX) throw new IllegalStateException("no more than " + MAX + " players can be hidden");
        if (hidden) players.put(player.uuid(), name);
        else players.remove(player.uuid());
        try {
            Map<String, String> entries = new java.util.TreeMap<>();
            players.forEach((uuid, n) -> entries.put(uuid.toString(), n));
            file.write(entries);
        } catch (IOException e) {
            if (before == null) players.remove(player.uuid());
            else players.put(player.uuid(), before);
            throw new IllegalStateException("the players who are hidden can't be saved: " + e.getMessage(), e);
        }
        return hidden ? before == null : true;
    }
}
