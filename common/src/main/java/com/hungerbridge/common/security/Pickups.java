package com.hungerbridge.common.security;

import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** {@code pickups.json}: secrets waiting to be collected once, each until it expires. */
final class Pickups {

    /** The shortest lifetime of a link, whatever is asked for. */
    private static final int MIN_TTL_SECONDS = 60;

    private final Logger logger;
    private final LongSupplier clock;
    private final JsonFile<TokenManager.PickupRecord> file;
    private final Map<String, TokenManager.PickupRecord> pickups = new ConcurrentHashMap<>();

    /** @param clock the time in epoch seconds */
    Pickups(Path storageDir, Logger logger, LongSupplier clock) {
        this.clock = clock;
        this.logger = logger;
        this.file = new JsonFile<>(storageDir.resolve("pickups.json"), new TypeToken<>() {}, logger);
        pickups.putAll(file.read());
        sweep();
    }

    /** A link for the token's secret. It replaces the token's earlier links: their secret is no longer valid. */
    synchronized TokenManager.IssueResult issue(String tokenId, String secret, int ttlSeconds) {
        pickups.values().removeIf(p -> tokenId.equals(p.tokenId));
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        TokenManager.PickupRecord record = new TokenManager.PickupRecord();
        record.pickupId = UUID.randomUUID().toString();
        record.passkey = RequestSigning.bytesToHex(random);
        record.tokenId = tokenId;
        record.secret = secret;
        record.expiresAt = clock.getAsLong() + Math.max(MIN_TTL_SECONDS, ttlSeconds);
        pickups.put(record.pickupId, record);
        save();

        TokenManager.IssueResult result = new TokenManager.IssueResult();
        result.pickupId = record.pickupId;
        result.passkey = record.passkey;
        result.tokenId = tokenId;
        return result;
    }

    /** Whether the token still has a link that works. */
    synchronized boolean isWaiting(String tokenId) {
        return pickups.values().stream().anyMatch(p -> tokenId.equals(p.tokenId) && p.expiresAt >= clock.getAsLong());
    }

    /** Returns and removes the record; null if there is none, it expired, or the passkey is wrong. */
    synchronized TokenManager.PickupRecord consume(String pickupId, String passkey) {
        TokenManager.PickupRecord record = pickups.get(pickupId);
        if (record == null || passkey == null || passkey.isBlank() || record.passkey == null
                || !MessageDigest.isEqual(passkey.getBytes(StandardCharsets.UTF_8), record.passkey.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        pickups.remove(pickupId);
        save();
        return record.expiresAt < clock.getAsLong() ? null : record;
    }

    /** Invalidates the token's links. */
    synchronized void discard(String tokenId) {
        if (pickups.values().removeIf(p -> tokenId.equals(p.tokenId))) save();
    }

    synchronized void sweep() {
        long now = clock.getAsLong();
        if (!pickups.values().removeIf(p -> p.expiresAt < now)) return;
        save();
        if (logger != null) logger.info("Swept expired pickup records");
    }

    private void save() {
        try {
            file.write(pickups);
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to persist pickups: " + e.getMessage());
        }
    }
}
