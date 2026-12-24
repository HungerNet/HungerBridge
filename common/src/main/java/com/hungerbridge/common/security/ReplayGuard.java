package com.hungerbridge.common.security;

import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.PrivateFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Accepts every signed request once: which timestamps are recent enough, and which nonces were
 * used. {@code sessions.json} is a snapshot of the nonces and {@code sessions.journal} the ones
 * since then, so that a restart doesn't make a request valid again.
 */
final class ReplayGuard {

    static final long DEFAULT_SKEW_SECONDS = 300L;

    private final Logger logger;
    private final JsonFile<Long> snapshot;
    private final Path journal;
    private final Object fileLock = new Object();

    /** {@code tokenId:nonce} to the epoch second from which on it can be forgotten. */
    private final ConcurrentHashMap<String, Long> nonceExpiries = new ConcurrentHashMap<>();
    private volatile long allowedSkewSeconds = DEFAULT_SKEW_SECONDS;
    /** Requests signed before this are too old whatever the window is, see {@link #setAllowedSkewSeconds}. */
    private volatile long notBefore = 0L;

    ReplayGuard(Path storageDir, Logger logger) {
        this.logger = logger;
        this.snapshot = new JsonFile<>(storageDir.resolve("sessions.json"), new TypeToken<>() {}, logger);
        this.journal = storageDir.resolve("sessions.journal");
        load();
    }

    private void load() {
        nonceExpiries.putAll(snapshot.read());
        try {
            PrivateFiles.createFile(journal);
            for (String line : Files.readAllLines(journal, StandardCharsets.UTF_8)) {
                int space = line.indexOf(' ');
                try {
                    if (space > 0) nonceExpiries.put(line.substring(space + 1), Long.parseLong(line.substring(0, space)));
                } catch (NumberFormatException ignored) {
                    // the last line of a server that crashed
                }
            }
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to load " + journal + ": " + e.getMessage());
        }
        if (logger != null) logger.info("Loaded " + nonceExpiries.size() + " nonce sessions from: " + snapshot.path);
    }

    /** Whether a request signed at {@code timestamp} is neither too old nor from the future. */
    boolean inWindow(long timestamp, long skewOverride) {
        long now = Instant.now().getEpochSecond();
        long skew = skew(skewOverride);
        return timestamp >= now - skew && timestamp <= now + skew && timestamp >= notBefore;
    }

    /** Records the nonce; false if the token used it before. */
    boolean claim(String tokenId, String nonce, long timestamp, long skewOverride) {
        long expiry = timestamp + retention(skew(skewOverride));
        String key = tokenId + ":" + nonce;
        if (nonceExpiries.putIfAbsent(key, expiry) != null) return false;
        synchronized (fileLock) {
            try {
                Files.writeString(journal, expiry + " " + key + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                if (logger != null) logger.warn("Failed to save a nonce, replay protection would not survive a restart: " + e.getMessage());
            }
        }
        return true;
    }

    /**
     * Forgets the nonces whose requests are too old by now, and folds the journal into the snapshot.
     *
     * @return whether there were any
     */
    boolean sweep() {
        long now = Instant.now().getEpochSecond();
        if (!nonceExpiries.values().removeIf(expiry -> expiry < now)) return false;
        synchronized (fileLock) {
            try {
                snapshot.write(nonceExpiries);
                Files.write(journal, new byte[0], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                if (logger != null) logger.warn("Failed to persist sessions: " + e.getMessage());
            }
        }
        return true;
    }

    /**
     * Changes the accepted clock difference. A wider window must not accept requests again whose
     * nonces were already forgotten, so whatever was too old until now stays too old. That none
     * is remembered proves nothing: they are forgotten on schedule.
     */
    synchronized void setAllowedSkewSeconds(long seconds) {
        if (seconds <= 0L || seconds == allowedSkewSeconds) return;
        if (seconds > allowedSkewSeconds) {
            notBefore = Math.max(notBefore, Instant.now().getEpochSecond() - allowedSkewSeconds);
            long longer = retention(seconds) - retention(allowedSkewSeconds);
            if (longer > 0L) nonceExpiries.replaceAll((key, expiry) -> expiry + longer);
        }
        allowedSkewSeconds = seconds;
    }

    private long skew(long override) {
        return override > 0L ? override : allowedSkewSeconds;
    }

    /**
     * How long after its timestamp a request's nonce is remembered. At least the default window,
     * also when a shorter one is set: after a restart nobody knows what the window was before,
     * and {@link #setAllowedSkewSeconds} assumes the default.
     */
    private static long retention(long skewSeconds) {
        return Math.max(skewSeconds, DEFAULT_SKEW_SECONDS);
    }
}
