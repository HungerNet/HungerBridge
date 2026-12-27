package com.hungerbridge.common.security;

import com.hungerbridge.common.Logger;
import com.hungerbridge.common.PrivateFiles;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The API tokens: verifies the requests they sign, and creates, rotates and revokes them. The
 * parts are {@link TokenStore} (tokens and their keys), {@link Pickups} (one-time links for
 * new secrets), {@link ReplayGuard} (every request counts once) and {@link RequestSigning}
 * (what is signed). All of it is kept in {@code storage/} of the config directory.
 */
public final class TokenManager {

    public static final long DEFAULT_SKEW_SECONDS = ReplayGuard.DEFAULT_SKEW_SECONDS;
    /** Longest accepted {@code X-Auth-Nonce} and {@code X-Auth-Id}: both are kept in memory. */
    public static final int MAX_NONCE_LENGTH = 128;
    public static final int MAX_ID_LENGTH = 128;
    /** Usable tokens that one token of the console and those it led to can have created. */
    public static final int MAX_MINTED = 100;
    /** The lifetime of a minted token when none is asked for. */
    public static final long DEFAULT_MINTED_SECONDS = 86_400L;
    /** 100 years; a larger number would overflow into one that means "never". */
    public static final long MAX_EXPIRY_SECONDS = 100L * 366 * 86_400;

    public static final class Token {
        public String id;
        public String salt;
        public boolean revoked = false;
        public List<String> permissions = new ArrayList<>();
        public String policyId;
        public long createdAt = 0L;
        /** Epoch seconds, 0 = never. */
        public long expiry = 0L;
        /** What a minted token is for, in the words of its creator; {@code null} if it didn't say. */
        public String name;
        /** The token that created this one through the API; {@code null} for a token of the console. */
        public String mintedBy;
        /** The token of the console at the start of the chain of {@link #mintedBy}. */
        public String rootId;
        /**
         * The own permissions of {@link #rootId}. A minted token has only those of its
         * {@link #permissions} that this list or its policy grants.
         */
        public List<String> ceiling;

        /** Whose limits its requests count towards: a token gets no more of them by creating others. */
        public String limitId() {
            return rootId == null ? id : rootId;
        }

        public boolean isExpired() {
            return expiry > 0L && Instant.now().getEpochSecond() > expiry;
        }
    }

    /** A secret waiting to be collected; in plain text, so only for a short time. */
    public static final class PickupRecord {
        public String pickupId;
        public String passkey;
        public String tokenId;
        public String secret;
        public long expiresAt;
    }

    /** What the new token's owner needs to collect its secret. */
    public static final class IssueResult {
        public String pickupId;
        public String passkey;
        public String tokenId;
    }

    /** Why a token could not create or change another one. */
    public static final class TokenException extends Exception {
        public enum Reason { CALLER_NOT_USABLE, NOT_FOUND, NOT_ACTIVE, PERMISSION_NOT_HELD, EXPIRY_TOO_LATE, TOO_MANY }

        public final Reason reason;

        TokenException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    public enum VerifyResult {
        OK,
        NO_TOKEN,
        REVOKED,
        EXPIRED,
        BAD_TIMESTAMP,
        NONCE_REPLAY,
        /** Authentic, but the token sent more requests than can be remembered. */
        TOO_MANY,
        BAD_SIGNATURE,
        INTERNAL_ERROR
    }

    private final Logger logger;
    private final TokenStore store;
    private final Pickups pickups;
    private final ReplayGuard replays;
    private volatile boolean debugEnabled = false;

    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "HungerBridge-TokenSweeper");
        t.setDaemon(true);
        return t;
    });

    public TokenManager(Path configDir, Logger logger) {
        this.logger = logger;
        Path storageDir = configDir.resolve("storage");
        try {
            PrivateFiles.createDirectory(storageDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create storage directory " + storageDir + " with owner-only permissions", e);
        }
        this.store = new TokenStore(storageDir, logger);
        this.pickups = new Pickups(storageDir, logger);
        this.replays = new ReplayGuard(storageDir, logger);
        sweeper.scheduleAtFixedRate(() -> sweep("pickups", pickups::sweep), 300, 300, TimeUnit.SECONDS);
        sweeper.scheduleAtFixedRate(() -> sweep("nonces", this::sweepNonces), 60, 60, TimeUnit.SECONDS);
    }

    private void sweepNonces() {
        if (replays.sweep() && logger != null && debugEnabled) logger.debug("Swept expired nonce sessions");
    }

    /** An exception would end the schedule. */
    private void sweep(String what, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            if (logger != null) logger.warn("Failed to remove expired " + what + ": " + e.getMessage());
        }
    }

    public void shutdown() {
        sweeper.shutdownNow();
    }

    public void setDebug(boolean enabled) { this.debugEnabled = enabled; }

    /** See {@link ReplayGuard#setAllowedSkewSeconds}. */
    public void setAllowedSkewSeconds(long seconds) {
        replays.setAllowedSkewSeconds(seconds);
    }

    // --- verifying requests ---------------------------------------------------------------

    /**
     * Whether the request is authentic; changes nothing. Check order matters for security:
     * <ol>
     *   <li>timestamp window, <i>before</i> the token lookup so a stale request is answered
     *       identically whether or not the token exists (no enumeration);</li>
     *   <li>token lookup and signature: unknown token and wrong signature are
     *       indistinguishable ({@code NO_TOKEN} / {@code BAD_SIGNATURE} are both reported to
     *       clients as {@code invalid_credentials}).</li>
     * </ol>
     *
     * @param signed             the string the client signed
     * @param allowedSkewSeconds 0 for the configured one
     */
    public VerifyResult verifySignature(String tokenId, String timestampStr, String nonce, String signature, String signed, long allowedSkewSeconds) {
        try {
            long timestamp;
            try {
                timestamp = Long.parseLong(timestampStr == null ? "" : timestampStr.trim());
            } catch (NumberFormatException e) {
                return VerifyResult.BAD_TIMESTAMP;
            }
            if (!replays.inWindow(timestamp, allowedSkewSeconds)) return VerifyResult.BAD_TIMESTAMP;

            if (tokenId == null || signature == null || nonce == null || nonce.isBlank() || nonce.length() > MAX_NONCE_LENGTH) return VerifyResult.NO_TOKEN;
            Token token = store.get(tokenId);
            // An unknown token costs the same work as a known one.
            byte[] key = token == null ? store.key("", "00") : store.key(token.id, token.salt);
            boolean match = RequestSigning.constantTimeEqualsHex(RequestSigning.hmacHex(key, signed), signature) && token != null;
            if (token != null && logger != null && debugEnabled) {
                // Non-secret diagnostics only, at a dedicated level distinct from DEBUG.
                String text = signed.length() > 512 ? signed.substring(0, 512) + "..." : signed;
                logger.debug("[HMAC] tokenId=" + tokenId + " match=" + match + " signed_string=" + text.replace("\n", "\\n"));
            }
            return match ? VerifyResult.OK : token == null ? VerifyResult.NO_TOKEN : VerifyResult.BAD_SIGNATURE;
        } catch (Exception e) {
            if (logger != null) logger.error("HMAC verification error: " + e.getMessage());
            return VerifyResult.INTERNAL_ERROR;
        }
    }

    /**
     * Whether an authentic request ({@link #verifySignature} returned OK) would be accepted; changes
     * nothing. {@code salt} is the token's from before the signature was verified: a token that was
     * rotated, or removed and created again since then, is not the one that signed.
     */
    public VerifyResult check(String tokenId, String salt, String nonce) {
        Token token = store.get(tokenId);
        if (token == null || !Objects.equals(token.salt, salt)) return VerifyResult.NO_TOKEN;
        if (token.revoked) return VerifyResult.REVOKED;
        if (token.isExpired()) return VerifyResult.EXPIRED;
        return replays.isUsed(tokenId, nonce) ? VerifyResult.NONCE_REPLAY : VerifyResult.OK;
    }

    /**
     * Accepts an authentic request once: what {@link #check} lets through has its nonce recorded.
     * So only requests with a usable token are stored, and forged ones can't burn a nonce.
     */
    public VerifyResult commit(String tokenId, String salt, String timestampStr, String nonce, long allowedSkewSeconds) {
        VerifyResult result = check(tokenId, salt, nonce);
        if (result != VerifyResult.OK) return result;
        return replays.claim(tokenId, store.get(tokenId) instanceof Token t ? t.limitId() : tokenId, nonce, Long.parseLong(timestampStr.trim()), allowedSkewSeconds);
    }

    /** {@link #verifySignature} of a version 1 signature, followed by {@link #commit}. */
    public VerifyResult verifyHmacDetailed(String tokenId, String timestampStr, String nonce, String signature, String method, String path, String canonicalBody, long allowedSkewSeconds) {
        String signed = (method == null ? "" : method.trim().toUpperCase(Locale.ROOT)) + "\n" + RequestSigning.normalizePath(path) + "\n" + timestampStr + "\n" + nonce
                + "\n" + (canonicalBody == null ? "" : canonicalBody);
        Token token = tokenId == null ? null : store.get(tokenId);
        String salt = token == null ? null : token.salt;
        VerifyResult result = verifySignature(tokenId, timestampStr, nonce, signature, signed, allowedSkewSeconds);
        return result == VerifyResult.OK ? commit(tokenId, salt, timestampStr, nonce, allowedSkewSeconds) : result;
    }

    public boolean verifyHmac(String tokenId, String timestampStr, String nonce, String signature, String method, String path, String canonicalBody, long allowedSkewSeconds) {
        return verifyHmacDetailed(tokenId, timestampStr, nonce, signature, method, path, canonicalBody, allowedSkewSeconds) == VerifyResult.OK;
    }

    /**
     * True while the token is the same one with the same secret ({@code salt}), not revoked and
     * not expired. For requests that outlive their authentication (streams).
     */
    public boolean isUsable(String tokenId, String salt) {
        Token t = store.get(tokenId);
        return t != null && !t.revoked && !t.isExpired() && Objects.equals(t.salt, salt);
    }

    // --- managing tokens ------------------------------------------------------------------

    /** Every token by id, as a live view. */
    public Map<String, Token> listTokens() {
        return store.all();
    }

    public byte[] deriveTokenKey(String tokenId, String saltHex) {
        return store.key(tokenId, saltHex);
    }

    public Token createToken(String id, List<String> permissions) {
        return createToken(id, permissions, 0L);
    }

    /** Null if a token has this id already. */
    public Token createToken(String id, List<String> permissions, long expirySeconds) {
        return store.create(id, null, permissions, expirySeconds);
    }

    /** Creates a token for a policy, and a link for its secret. Null if a token has this id already. */
    public synchronized IssueResult issueForPolicy(String id, String policyId, long expirySeconds, int pickupTtlSeconds) {
        return withPickup(store.create(id, policyId, null, expirySeconds), pickupTtlSeconds);
    }

    /** Like {@link #issueForPolicy}, with permissions of the token's own. */
    public synchronized IssueResult issueTokenWithPickup(String id, long expirySeconds, List<String> permissions, int pickupTtlSeconds) {
        return withPickup(store.create(id, null, permissions, expirySeconds), pickupTtlSeconds);
    }

    /**
     * Creates a token on behalf of another one, which can never do more than its creator: it has the
     * creator's policy with all its limits, only permissions that the creator has, and ends no later.
     * It is revoked when the creator is revoked or gets a new secret, and removed with it.
     *
     * @param salt          of the secret that signed the request: whoever holds an older one can't mint
     * @param held          the creator's effective permissions
     * @param permissions   what the new token gets
     * @param name          what it is for, or {@code null}
     * @param expirySeconds 0 = never, {@code null} = {@link #DEFAULT_MINTED_SECONDS}, or less if the creator ends before
     */
    public synchronized Token mint(String creatorId, String salt, List<String> held, List<String> permissions, String name, Long expirySeconds) throws TokenException {
        for (String node : permissions) {
            if (!Permissions.matches(node, held)) {
                throw new TokenException(TokenException.Reason.PERMISSION_NOT_HELD, "The token can't grant '" + node + "', which it doesn't have itself");
            }
        }
        return store.mint(creatorId, salt, permissions, name, expirySeconds);
    }

    /** What {@link #rotateAs}, {@link #revokeAs} and {@link #removeAs} did. */
    public record Change(Token token, boolean changed, int alsoEnded) {}

    /** {@link #rotateToken} on behalf of a token: itself, or one that goes back to it. {@code salt}: see {@link #mint}. */
    public synchronized Change rotateAs(String callerId, String salt, String id) throws TokenException {
        store.requireManageable(callerId, salt, id);
        int others = mintedFrom(id).size();
        Token rotated = rotateToken(id);
        if (rotated == null) throw new TokenException(TokenException.Reason.NOT_ACTIVE, "The token is revoked or expired, so it can't get a new secret");
        return new Change(rotated, true, others);
    }

    /** {@link #revokeToken}, for the same tokens as {@link #rotateAs}. */
    public synchronized Change revokeAs(String callerId, String salt, String id) throws TokenException {
        Token token = store.requireManageable(callerId, salt, id);
        boolean active = !token.revoked;
        int others = mintedFrom(id).size();
        if (active) revokeToken(id);
        return new Change(token, active, others);
    }

    /** {@link #removeToken}, for the same tokens as {@link #rotateAs}. */
    public synchronized Change removeAs(String callerId, String salt, String id) throws TokenException {
        Token token = store.requireManageable(callerId, salt, id);
        int others = mintedFrom(id).size();
        removeToken(id);
        return new Change(token, true, others);
    }

    /** Every token that goes back to {@code id}, also the ended ones, oldest first. */
    public List<Token> allMintedFrom(String id) {
        return store.descendants(id).stream().sorted(java.util.Comparator.comparingLong((Token t) -> t.createdAt).thenComparing(t -> t.id)).toList();
    }

    /** The usable tokens that {@code id} created, and those that they did. */
    public List<Token> mintedFrom(String id) {
        return store.descendants(id).stream().filter(t -> !t.revoked && !t.isExpired()).toList();
    }

    /** Gives an active token a new secret; its expiry stays. The tokens it created are revoked. Null for an unknown, revoked or expired token. */
    public synchronized Token rotateToken(String id) {
        Token t = store.rotate(id);
        if (t != null) pickups.discard(id);
        return t;
    }

    public synchronized IssueResult rotateTokenWithPickup(String id, int pickupTtlSeconds) {
        return withPickup(store.rotate(id), pickupTtlSeconds);
    }

    private IssueResult withPickup(Token t, int ttlSeconds) {
        return t == null ? null : pickups.issue(t.id, RequestSigning.bytesToHex(store.key(t.id, t.salt)), ttlSeconds);
    }

    public void setTokenPolicyId(String tokenId, String policyId) {
        store.setPolicy(tokenId, policyId);
    }

    public synchronized boolean revokeToken(String id) {
        if (!store.revoke(id)) return false;
        pickups.discard(id);
        return true;
    }

    public synchronized boolean removeToken(String id) {
        if (!store.remove(id)) return false;
        pickups.discard(id);
        return true;
    }

    /** Hands out a secret once. Null if there is none to collect, it expired, or the passkey is wrong. */
    public PickupRecord consumePickup(String pickupId, String passkey) {
        return pickups.consume(pickupId, passkey);
    }
}
