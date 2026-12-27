package com.hungerbridge.common.security;

import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.PrivateFiles;
import com.hungerbridge.common.security.TokenManager.TokenException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code tokens.json} and {@code master.key}. A token's secret is stored nowhere: it is derived
 * from the master key, the token's id and its salt, so a new salt is a new secret.
 */
final class TokenStore {

    private final Logger logger;
    private final JsonFile<TokenManager.Token> file;
    private final byte[] masterKey;
    private final Map<String, TokenManager.Token> tokens = new ConcurrentHashMap<>();

    TokenStore(Path storageDir, Logger logger) {
        this.logger = logger;
        this.masterKey = loadOrCreateMasterKey(storageDir.resolve("master.key"), logger);
        this.file = new JsonFile<>(storageDir.resolve("tokens.json"), new TypeToken<>() {}, logger);
        tokens.putAll(file.read());
        if (logger != null) logger.info("Loaded " + tokens.size() + " tokens from: " + file.path);
    }

    private static byte[] loadOrCreateMasterKey(Path path, Logger logger) {
        try {
            if (Files.exists(path)) {
                PrivateFiles.createFile(path); // restricts the existing file
                byte[] key = Files.readAllBytes(path);
                if (key.length < 32) {
                    throw new IllegalStateException(path + " is damaged (" + key.length + " bytes instead of 32). Restore it from a backup, or delete it"
                            + " and rotate every token");
                }
                return key;
            }
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            PrivateFiles.write(path, key);
            if (logger != null) logger.info("Generated master key: " + path);
            return key;
        } catch (IOException e) {
            throw new RuntimeException("Failed to load/create master key", e);
        }
    }

    TokenManager.Token get(String id) {
        return id == null ? null : tokens.get(id);
    }

    Map<String, TokenManager.Token> all() {
        return Collections.unmodifiableMap(tokens);
    }

    byte[] key(String tokenId, String saltHex) {
        return RequestSigning.deriveSecret(masterKey, RequestSigning.hexToBytes(saltHex), tokenId);
    }

    /** Null if the id is taken. {@code id} may be null for a random one. */
    synchronized TokenManager.Token create(String id, String policyId, List<String> permissions, long expirySeconds) {
        if (expirySeconds < 0L || expirySeconds > TokenManager.MAX_EXPIRY_SECONDS) throw new IllegalArgumentException("invalid expiry: " + expirySeconds);
        String effectiveId = id != null && !id.isBlank() ? id : UUID.randomUUID().toString().replace("-", "");
        if (effectiveId.length() > TokenManager.MAX_ID_LENGTH || !effectiveId.equals(effectiveId.trim())
                || effectiveId.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
            throw new IllegalArgumentException("a token id is at most " + TokenManager.MAX_ID_LENGTH + " printable ASCII characters");
        }
        if (tokens.containsKey(effectiveId)) {
            if (logger != null) logger.warn("Create token failed: id already exists: " + effectiveId);
            return null;
        }
        TokenManager.Token t = new TokenManager.Token();
        t.id = effectiveId;
        t.salt = newSalt();
        t.policyId = policyId;
        t.createdAt = Instant.now().getEpochSecond();
        t.expiry = expirySeconds > 0L ? t.createdAt + expirySeconds : 0L;
        if (permissions != null) t.permissions = new ArrayList<>(permissions);

        add(t);
        return t;
    }

    private void add(TokenManager.Token t) {
        tokens.put(t.id, t);
        try {
            save();
        } catch (IllegalStateException e) {
            tokens.remove(t.id);
            throw new IllegalStateException("the token was not created: cannot write " + file.path, e);
        }
    }

    /** The caller, unless it was revoked, rotated or removed since its request was authenticated. */
    private TokenManager.Token requireUsable(String callerId, String salt) throws TokenException {
        TokenManager.Token caller = get(callerId);
        if (caller == null || caller.revoked || caller.isExpired() || !Objects.equals(caller.salt, salt)) {
            throw new TokenException(TokenException.Reason.CALLER_NOT_USABLE, "The token can no longer be used");
        }
        return caller;
    }

    /**
     * The token {@code id} if the caller may change it: itself or one that goes back to it. Any other could have
     * more permissions, and with a new secret the caller would have them too. That one exists is not told.
     */
    synchronized TokenManager.Token requireManageable(String callerId, String salt, String id) throws TokenException {
        TokenManager.Token caller = requireUsable(callerId, salt);
        if (caller.id.equals(id)) return caller;
        return descendants(callerId).stream().filter(t -> t.id.equals(id)).findFirst()
                .orElseThrow(() -> new TokenException(TokenException.Reason.NOT_FOUND, "This token created no token with that id"));
    }

    /** See {@link TokenManager#mint}, which has checked the permissions. */
    synchronized TokenManager.Token mint(String creatorId, String salt, List<String> permissions, String name, Long expirySeconds) throws TokenException {
        TokenManager.Token creator = requireUsable(creatorId, salt);
        if (expirySeconds != null && (expirySeconds < 0L || expirySeconds > TokenManager.MAX_EXPIRY_SECONDS)) {
            throw new IllegalArgumentException("invalid expiry: " + expirySeconds);
        }
        long now = Instant.now().getEpochSecond();
        long expiry = expirySeconds == null ? now + TokenManager.DEFAULT_MINTED_SECONDS : expirySeconds == 0L ? 0L : now + expirySeconds;
        if (creator.expiry > 0L && (expiry == 0L || expiry > creator.expiry)) {
            if (expirySeconds != null) {
                throw new TokenException(TokenException.Reason.EXPIRY_TOO_LATE, "The new token can't expire after the one that creates it, which has "
                        + Math.max(0L, creator.expiry - now) + " seconds left");
            }
            expiry = creator.expiry;
        }

        String rootId = creator.limitId();
        List<TokenManager.Token> minted = descendants(rootId);
        if (minted.size() >= TokenManager.MAX_MINTED) {
            // Only now, so that clients of an ended token are told why for as long as there is room.
            minted.stream().filter(t -> t.revoked || t.isExpired()).forEach(t -> tokens.remove(t.id));
            if (descendants(rootId).size() >= TokenManager.MAX_MINTED) {
                throw new TokenException(TokenException.Reason.TOO_MANY, "There are " + TokenManager.MAX_MINTED + " tokens in use that were created this way");
            }
        }

        TokenManager.Token t = new TokenManager.Token();
        t.id = UUID.randomUUID().toString().replace("-", "");
        t.salt = newSalt();
        t.policyId = creator.policyId;
        t.permissions = new ArrayList<>(permissions);
        t.createdAt = now;
        t.expiry = expiry;
        t.name = name;
        t.mintedBy = creator.id;
        t.rootId = rootId;
        List<String> ceiling = creator.mintedBy == null ? creator.permissions : creator.ceiling;
        t.ceiling = ceiling == null ? new ArrayList<>() : new ArrayList<>(ceiling);
        add(t);
        return t;
    }

    /** The tokens that {@code id} minted, those that they minted, and so on. */
    synchronized List<TokenManager.Token> descendants(String id) {
        List<TokenManager.Token> found = new ArrayList<>();
        Set<String> creators = new HashSet<>(Set.of(id));
        List<TokenManager.Token> rest = new ArrayList<>(tokens.values());
        rest.removeIf(t -> t.mintedBy == null || t.id.equals(id));
        for (boolean more = true; more; ) {
            List<TokenManager.Token> next = rest.stream().filter(t -> creators.contains(t.mintedBy)).toList();
            more = !next.isEmpty();
            found.addAll(next);
            rest.removeAll(next);
            next.forEach(t -> creators.add(t.id));
        }
        return found;
    }

    synchronized void setPolicy(String id, String policyId) {
        TokenManager.Token t = get(id);
        if (t == null) return;
        t.policyId = policyId;
        descendants(id).forEach(minted -> minted.policyId = policyId);
        save();
    }

    synchronized boolean revoke(String id) {
        TokenManager.Token t = get(id);
        if (t == null) return false;
        t.revoked = true;
        descendants(id).forEach(minted -> minted.revoked = true);
        save();
        return true;
    }

    synchronized boolean remove(String id) {
        if (get(id) == null) return false;
        List<TokenManager.Token> minted = descendants(id);
        tokens.remove(id);
        minted.forEach(t -> tokens.remove(t.id));
        save();
        return true;
    }

    /** Null for an unknown, revoked or expired token. */
    synchronized TokenManager.Token rotate(String id) {
        TokenManager.Token t = get(id);
        if (t == null || t.revoked || t.isExpired()) return null;
        t.salt = newSalt();
        // Whoever had the old secret may have created them to keep their access.
        descendants(id).forEach(minted -> minted.revoked = true);
        save();
        return t;
    }

    private static String newSalt() {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return RequestSigning.bytesToHex(salt);
    }

    /** @throws IllegalStateException the change is active, but would be lost with a restart */
    private void save() {
        try {
            file.write(tokens);
        } catch (IOException e) {
            throw new IllegalStateException("the change is active now but was NOT saved, and a restart would undo it: cannot write " + file.path + " (" + e + ")", e);
        }
    }
}
