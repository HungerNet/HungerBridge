package com.hungerbridge.common.security;

import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code usage.json}: how much each token was used. Counted in memory and written once a minute,
 * so a crash loses the last one.
 */
public final class TokenUsage {

    /**
     * @param lastUsed epoch seconds, 0 = never
     * @param requests accepted ones
     * @param limited  those over a limit
     */
    public record Entry(long lastUsed, long requests, long limited) {
        static final Entry NONE = new Entry(0L, 0L, 0L);
    }

    /** In the file: a class, because Gson only knows records in newer versions. */
    private static final class Stored {
        long lastUsed;
        long requests;
        long limited;
    }

    private final Logger logger;
    private final JsonFile<Stored> file;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private volatile boolean changed;

    TokenUsage(Path storageDir, Logger logger) {
        this.logger = logger;
        this.file = new JsonFile<>(storageDir.resolve("usage.json"), new TypeToken<>() {}, logger);
        file.read().forEach((id, s) -> entries.put(id, new Entry(s.lastUsed, s.requests, s.limited)));
    }

    /** Only for authentic requests: every id takes memory. */
    void count(String tokenId, boolean accepted) {
        long now = Instant.now().getEpochSecond();
        entries.merge(tokenId, new Entry(now, accepted ? 1L : 0L, accepted ? 0L : 1L),
                (before, one) -> new Entry(now, before.requests + one.requests, before.limited + one.limited));
        changed = true;
    }

    Entry of(String tokenId) {
        return entries.getOrDefault(tokenId, Entry.NONE);
    }

    void forget(String tokenId) {
        if (entries.remove(tokenId) != null) changed = true;
    }

    /** @param tokens the ids that exist; the others are forgotten */
    synchronized void save(Set<String> tokens) {
        if (entries.keySet().retainAll(tokens)) changed = true;
        if (!changed) return;
        changed = false;
        Map<String, Stored> stored = new java.util.HashMap<>();
        entries.forEach((id, e) -> {
            Stored s = new Stored();
            s.lastUsed = e.lastUsed;
            s.requests = e.requests;
            s.limited = e.limited;
            stored.put(id, s);
        });
        try {
            file.write(stored);
        } catch (IOException e) {
            changed = true;
            if (logger != null) logger.warn("Failed to save how much the tokens are used: " + e.getMessage());
        }
    }
}
