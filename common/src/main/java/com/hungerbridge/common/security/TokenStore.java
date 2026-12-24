package com.hungerbridge.common.security;

import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.PrivateFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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

        tokens.put(effectiveId, t);
        try {
            save();
        } catch (IllegalStateException e) {
            tokens.remove(effectiveId);
            throw new IllegalStateException("the token was not created: cannot write " + file.path, e);
        }
        return t;
    }

    synchronized void setPolicy(String id, String policyId) {
        TokenManager.Token t = get(id);
        if (t == null) return;
        t.policyId = policyId;
        save();
    }

    synchronized boolean revoke(String id) {
        TokenManager.Token t = get(id);
        if (t == null) return false;
        t.revoked = true;
        save();
        return true;
    }

    synchronized boolean remove(String id) {
        if (get(id) == null) return false;
        tokens.remove(id);
        save();
        return true;
    }

    /** Null for an unknown, revoked or expired token. */
    synchronized TokenManager.Token rotate(String id) {
        TokenManager.Token t = get(id);
        if (t == null || t.revoked || t.isExpired()) return null;
        t.salt = newSalt();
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
