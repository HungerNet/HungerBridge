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
import java.util.Iterator;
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
    /** About what a nonce takes in memory. */
    private static final long BYTES_PER_NONCE = 256L;

    /**
     * When a nonce can be forgotten: after both times. The clock alone doesn't decide, because a
     * request that is too old while the clock is ahead is valid again once somebody corrects it.
     *
     * @param expiry    epoch second from which on the request is too old
     * @param keepUntil the same in {@code System.nanoTime}, which nobody can set
     * @param share     what its token has here
     */
    private record Expiry(long expiry, long keepUntil, Share share) {}

    /** How many of the nonces are of one token. */
    private static final class Share {
        int nonces;
    }

    private final Logger logger;
    private final JsonFile<Long> snapshot;
    private final Path journal;
    private final LongSupplier clock;
    private final LongSupplier nanoTime;

    /** By {@code tokenId:nonce}. */
    private final ConcurrentHashMap<String, Expiry> nonces = new ConcurrentHashMap<>();
    /** By token id, of those that have nonces. */
    private final Map<String, Share> shares = new HashMap<>();
    /** From this many on, only tokens with less than their share get another one: see {@link #claim}. */
    private final int maxNonces;
    private boolean warned;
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
        this(storageDir, logger, clock, nanoTime, maxNonces(Runtime.getRuntime().maxMemory()));
    }

    ReplayGuard(Path storageDir, Logger logger, LongSupplier clock, LongSupplier nanoTime, int maxNonces) {
        this.maxNonces = maxNonces;
        this.logger = logger;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.snapshot = new JsonFile<>(storageDir.resolve("sessions.json"), new TypeToken<>() {}, logger);
        this.journal = storageDir.resolve("sessions.journal");
        load();
    }

    /** What fits in an eighth of the memory. The default rate limit of a token allows about 3000. */
    static int maxNonces(long memory) {
        return (int) Math.max(50_000L, Math.min(1_000_000L, memory / 8 / BYTES_PER_NONCE));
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
        expiries.forEach((key, expiry) -> {
            Share share = share(key.substring(0, Math.max(0, key.indexOf(':'))));
            share.nonces++;
            nonces.put(key, new Expiry(expiry, keepUntil, share));
        });
        if (logger != null) logger.info("Loaded " + nonces.size() + " nonce sessions from: " + snapshot.path);
    }

    /** Whether a request signed at {@code timestamp} is neither too old nor from the future. */
    boolean inWindow(long timestamp, long skewOverride) {
        long now = clock.getAsLong();
        long skew = skew(skewOverride);
        return timestamp >= now - skew && timestamp <= now + skew && timestamp >= notBefore;
    }

    int size() {
        return nonces.size();
    }

    /** Whether the token used the nonce before. */
    boolean isUsed(String tokenId, String nonce) {
        return nonces.containsKey(key(tokenId, nonce));
    }

    private static String key(String tokenId, String nonce) {
        return tokenId + ":" + nonce;
    }

    private Share share(String tokenId) {
        return shares.computeIfAbsent(tokenId, id -> new Share());
    }

    /**
     * Records the nonce, unless the token used it before ({@code NONCE_REPLAY}) or there is no room
     * ({@code TOO_MANY}), which takes more requests than a rate limit lets through. No nonce is
     * forgotten to make room: whoever sends that many could make old requests valid again, also
     * those of other tokens. And those go on working, because the room is shared among the tokens.
     */
    synchronized TokenManager.VerifyResult claim(String tokenId, String nonce, long timestamp, long skewOverride) {
        return claim(tokenId, tokenId, nonce, timestamp, skewOverride);
    }

    /** @param shareId whose share of the room the nonce takes: a token's and those it created are one */
    synchronized TokenManager.VerifyResult claim(String tokenId, String shareId, String nonce, long timestamp, long skewOverride) {
        long expiry = timestamp + retention(skew(skewOverride));
        long keepUntil = nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(expiry - clock.getAsLong());
        String key = key(tokenId, nonce);
        if (nonces.containsKey(key)) return TokenManager.VerifyResult.NONCE_REPLAY;
        Share share = share(shareId);
        if (nonces.size() >= maxNonces && share.nonces >= maxNonces / shares.size()) {
            if (!warned && logger != null) {
                logger.warn("Token " + tokenId + " sent so many requests that no more can be remembered: it has to wait until the older ones"
                        + " are 5 to 10 minutes old. A rate limit in security.yaml prevents this.");
            }
            warned = true;
            return TokenManager.VerifyResult.TOO_MANY;
        }
        share.nonces++;
        nonces.put(key, new Expiry(expiry, keepUntil, share));
        try {
            Files.writeString(journal, expiry + " " + key + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to save a nonce, replay protection would not survive a restart: " + e.getMessage());
        }
        return TokenManager.VerifyResult.OK;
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
        boolean any = false;
        for (Iterator<Expiry> all = nonces.values().iterator(); all.hasNext(); ) {
            Expiry nonce = all.next();
            if (nonce.expiry >= now || nonce.keepUntil - time >= 0L) continue;
            all.remove();
            nonce.share.nonces--;
            any = true;
        }
        shares.values().removeIf(share -> share.nonces == 0);
        if (nonces.size() < maxNonces / 2) warned = false;
        if (!any) return false;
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
            if (longer > 0L) nonces.replaceAll((key, nonce) -> new Expiry(nonce.expiry + longer, nonce.keepUntil + TimeUnit.SECONDS.toNanos(longer), nonce.share));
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
