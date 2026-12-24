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
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Accepts every signed request once: which timestamps are recent enough, and which nonces were
 * used. {@code sessions.json} is a snapshot of the nonces and {@code sessions.journal} the ones
 * since then, so that a restart doesn't make a request valid again.
 */
final class ReplayGuard {

    static final long DEFAULT_SKEW_SECONDS = 300L;

    /**
     * When a nonce can be forgotten: after both times. The clock alone doesn't decide, because a
     * request that is too old while the clock is ahead is valid again once somebody corrects it.
     *
     * @param expiry    epoch second from which on the request is too old
     * @param keepUntil the same in {@code System.nanoTime}, which nobody can set
     */
    private record Expiry(long expiry, long keepUntil) {}

    private final Logger logger;
    private final JsonFile<Long> snapshot;
    private final Path journal;
    private final LongSupplier clock;
    private final LongSupplier nanoTime;

    /** By {@code tokenId:nonce}. */
    private final ConcurrentHashMap<String, Expiry> nonces = new ConcurrentHashMap<>();
    private volatile long allowedSkewSeconds = DEFAULT_SKEW_SECONDS;
    /** Requests signed before this are too old whatever the window is, see {@link #setAllowedSkewSeconds}. */
    private volatile long notBefore = 0L;
    /** When {@link #notBefore} was set ({@code System.nanoTime}). */
    private long notBeforeSince;

    ReplayGuard(Path storageDir, Logger logger) {
        this(storageDir, logger, () -> Instant.now().getEpochSecond(), System::nanoTime);
    }

    /** @param clock the time in epoch seconds */
    ReplayGuard(Path storageDir, Logger logger, LongSupplier clock, LongSupplier nanoTime) {
        this.logger = logger;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.snapshot = new JsonFile<>(storageDir.resolve("sessions.json"), new TypeToken<>() {}, logger);
        this.journal = storageDir.resolve("sessions.journal");
        load();
    }

    private void load() {
        Map<String, Long> expiries = new HashMap<>(snapshot.read());
        try {
            PrivateFiles.createFile(journal);
            for (String line : Files.readAllLines(journal, StandardCharsets.UTF_8)) {
                int space = line.indexOf(' ');
                try {
                    if (space > 0) expiries.put(line.substring(space + 1), Long.parseLong(line.substring(0, space)));
                } catch (NumberFormatException ignored) {
                    // the last line of a server that crashed
                }
            }
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to load " + journal + ": " + e.getMessage());
        }
        // Nobody knows whether the clock is right yet. No request is valid for longer than this.
        long keepUntil = nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(2 * DEFAULT_SKEW_SECONDS);
        expiries.forEach((key, expiry) -> nonces.put(key, new Expiry(expiry, keepUntil)));
        if (logger != null) logger.info("Loaded " + nonces.size() + " nonce sessions from: " + snapshot.path);
    }

    /** Whether a request signed at {@code timestamp} is neither too old nor from the future. */
    boolean inWindow(long timestamp, long skewOverride) {
        long now = clock.getAsLong();
        long skew = skew(skewOverride);
        return timestamp >= now - skew && timestamp <= now + skew && timestamp >= notBefore;
    }

    /** Whether the token used the nonce before. */
    boolean isUsed(String tokenId, String nonce) {
        return nonces.containsKey(key(tokenId, nonce));
    }

    private static String key(String tokenId, String nonce) {
        return tokenId + ":" + nonce;
    }

    /** Records the nonce; false if the token used it before. */
    synchronized boolean claim(String tokenId, String nonce, long timestamp, long skewOverride) {
        long expiry = timestamp + retention(skew(skewOverride));
        long keepUntil = nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(expiry - clock.getAsLong());
        String key = key(tokenId, nonce);
        if (nonces.putIfAbsent(key, new Expiry(expiry, keepUntil)) != null) return false;
        try {
            Files.writeString(journal, expiry + " " + key + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to save a nonce, replay protection would not survive a restart: " + e.getMessage());
        }
        return true;
    }

    /**
     * Forgets the nonces whose requests are too old by now, and folds the journal into the snapshot.
     *
     * @return whether there were any
     */
    synchronized boolean sweep() {
        long now = clock.getAsLong();
        long time = nanoTime.getAsLong();
        // By now no window reaches back that far, unless the clock was ahead: then this would refuse everybody.
        if (time - notBeforeSince > TimeUnit.SECONDS.toNanos(allowedSkewSeconds)) notBefore = 0L;
        if (!nonces.values().removeIf(nonce -> nonce.expiry < now && nonce.keepUntil - time < 0L)) return false;
        try {
            Map<String, Long> expiries = new HashMap<>();
            nonces.forEach((key, nonce) -> expiries.put(key, nonce.expiry));
            snapshot.write(expiries);
            Files.write(journal, new byte[0], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to persist sessions: " + e.getMessage());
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
            notBefore = Math.max(notBefore, clock.getAsLong() - allowedSkewSeconds);
            notBeforeSince = nanoTime.getAsLong();
            long longer = retention(seconds) - retention(allowedSkewSeconds);
            if (longer > 0L) nonces.replaceAll((key, nonce) -> new Expiry(nonce.expiry + longer, nonce.keepUntil + TimeUnit.SECONDS.toNanos(longer)));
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
