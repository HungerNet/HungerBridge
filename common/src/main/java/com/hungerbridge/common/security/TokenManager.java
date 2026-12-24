package com.hungerbridge.common.security;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.PrivateFiles;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Token manager implementing HMAC verification, nonce replay protection,
 * and JSON-backed token storage (each token is an id plus a hex secret; clients pass them separately).
 */
public final class TokenManager {

    public static final class BucketConfig {
        public int burst = 20;
        public int rps = 10;
    }

    public static final class RateLimitSettings {
        public final BucketConfig perIp = new BucketConfig();
        public final BucketConfig perToken = new BucketConfig();
        public final BucketConfig pickup = new BucketConfig();
    }

    /** The {@code rate-limits} of a parsed security.yaml; missing values keep their defaults. */
    @SuppressWarnings("unchecked")
    public static RateLimitSettings parseRateLimits(Map<String, Object> security) {
        RateLimitSettings out = new RateLimitSettings();
        out.perIp.burst = 20; out.perIp.rps = 10;
        out.perToken.burst = 10; out.perToken.rps = 5;
        out.pickup.burst = 5; out.pickup.rps = 2;
        if (security != null && security.get("rate-limits") instanceof Map) {
            Map<String, Object> rateLimits = (Map<String, Object>) security.get("rate-limits");
            readBucket(rateLimits, "per-ip", out.perIp);
            readBucket(rateLimits, "per-token", out.perToken);
            readBucket(rateLimits, "pickup", out.pickup);
        }
        return out;
    }

    private static void readBucket(Map<String, Object> root, String key, BucketConfig bucket) {
        if (root == null || key == null || !root.containsKey(key)) return;
        Object value = root.get(key);
        if (!(value instanceof Map)) return;
        Map<String, Object> map = (Map<String, Object>) value;
        Object burst = map.get("burst");
        Object rps = map.get("rps");
        if (burst instanceof Number) bucket.burst = ((Number) burst).intValue();
        if (rps instanceof Number) bucket.rps = ((Number) rps).intValue();
    }

    public static boolean constantTimeEqualsHex(String expected, String actual) {
        if (expected == null || actual == null) return expected == null && actual == null;
        byte[] a = expected.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        byte[] b = actual.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    public static byte[] deriveSecret(byte[] masterKey, byte[] salt, String id) {
        if (masterKey == null || salt == null || id == null) throw new IllegalArgumentException("masterKey, salt and id are required");
        return hkdfExpand(hkdfExtract(masterKey, salt), id.getBytes(StandardCharsets.UTF_8), 32);
    }

    public static String canonicalRequest(String method, String path, String timestamp, String nonce, String body) {
        String normalizedMethod = method == null ? "" : method.trim().toUpperCase(java.util.Locale.ROOT);
        String normalizedPath = normalizePath(path);
        String canonicalBody = canonicalizeBody(body);
        return normalizedMethod + "\n" + normalizedPath + "\n" + timestamp + "\n" + nonce + "\n" + canonicalBody;
    }

    /**
     * The query string as signature version 2 covers it: each {@code key=value} percent-decoded
     * (UTF-8, {@code +} is a literal plus), sorted by key then value (UTF-16 order), encoded
     * again with only the RFC 3986 unreserved characters left as they are. Empty without a query.
     *
     * @throws IllegalArgumentException an invalid percent escape
     */
    public static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return "";
        java.util.List<String[]> pairs = new java.util.ArrayList<>();
        for (String item : rawQuery.split("&")) {
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            pairs.add(new String[] {percentDecode(eq < 0 ? item : item.substring(0, eq)), eq < 0 ? "" : percentDecode(item.substring(eq + 1))});
        }
        pairs.sort(java.util.Comparator.<String[], String>comparing(p -> p[0]).thenComparing(p -> p[1]));
        StringBuilder sb = new StringBuilder();
        for (String[] p : pairs) {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(percentEncode(p[0])).append('=').append(percentEncode(p[1]));
        }
        return sb.toString();
    }

    private static String percentDecode(String s) {
        return java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String percentEncode(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~') sb.append(c);
            else sb.append(String.format("%%%02X", (int) c));
        }
        return sb.toString();
    }

    public static boolean permissionMatches(String node, List<String> permissions) {
        if (node == null || node.isBlank()) return false;
        if (permissions == null || permissions.isEmpty()) return false;
        for (String permission : permissions) {
            if (permission == null || permission.isBlank()) continue;
            if ("*".equals(permission)) return true;
            if (permission.equals(node)) return true;
            if (permission.endsWith(".*") && !Permissions.EXPLICIT_ONLY.contains(node)
                    && node.startsWith(permission.substring(0, permission.length() - 1))) return true;
        }
        return false;
    }

    public static String hmacHex(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return bytesToHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build HMAC", e);
        }
    }

    public static String normalizePath(String path) {
        String normalized = path == null ? "/" : path.trim();
        if (normalized.isEmpty()) return "/";
        if (normalized.startsWith("http://") || normalized.startsWith("https://")) {
            try {
                java.net.URI uri = java.net.URI.create(normalized);
                normalized = uri.getPath();
            } catch (Exception ignored) {
                normalized = normalized.replaceFirst("^[^/]+://[^/]+", "");
            }
        }
        normalized = normalized.split("\\?", 2)[0].split("#", 2)[0];
        if (normalized.isEmpty()) return "/";
        if (!normalized.startsWith("/")) normalized = "/" + normalized;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? "/" : normalized;
    }

    public static String canonicalizeBody(String body) {
        if (body == null || body.isBlank()) return "";
        String trimmed = body.trim();
        try {
            JsonElement element = JsonParser.parseString(trimmed);
            return canonicalizeJson(element);
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    public static String canonicalizeJson(JsonElement element) {
        if (element == null || element.isJsonNull()) return "null";
        if (element.isJsonPrimitive()) {
            var prim = element.getAsJsonPrimitive();
            if (prim.isString()) {
                return quoteJsonString(prim.getAsString());
            }
            // numbers and booleans: rely on GSON representation
            return prim.toString();
        }
        if (element.isJsonArray()) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (JsonElement child : element.getAsJsonArray()) {
                if (!first) sb.append(',');
                sb.append(canonicalizeJson(child));
                first = false;
            }
            sb.append(']');
            return sb.toString();
        }
        Map<String, JsonElement> sorted = new java.util.TreeMap<>();
        for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, JsonElement> entry : sorted.entrySet()) {
            if (!first) sb.append(',');
            sb.append(quoteJsonString(entry.getKey()));
            sb.append(':');
            sb.append(canonicalizeJson(entry.getValue()));
            first = false;
        }
        sb.append('}');
        return sb.toString();
    }

    // Quote a Java string using JSON string escaping and ensure ASCII output
    private static String quoteJsonString(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c > 0x7f) {
                        sb.append("\\u");
                        for (int shift = 12; shift >= 0; shift -= 4) sb.append(Character.forDigit(c >> shift & 0xf, 16));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    public byte[] deriveTokenSecret(Token token) {
        if (token == null || token.salt == null || token.salt.isBlank()) {
            throw new IllegalArgumentException("token does not have a usable salt");
        }
        return deriveSecret(masterKey, hexToBytes(token.salt), token.id);
    }

    private final Path storageDir;
    private final Path tokensFile;
    private final Path pickupsFile;
    private final Logger logger;

    // server-wide master key used to derive per-token HMAC keys via HKDF
    private final byte[] masterKey;

    private final Map<String, Token> tokens = new ConcurrentHashMap<>();
    private volatile boolean debugEnabled = false;

    private static final Gson GSON = new Gson();

    private final ScheduledExecutorService sweepExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "HungerBridge-TokenSweeper");
        t.setDaemon(true);
        return t;
    });

    public TokenManager(Path configDir, Logger logger) {
        this.logger = logger;
        this.storageDir = findAutogenStorageDir(configDir);
        this.tokensFile = storageDir.resolve("tokens.json");
        this.pickupsFile = storageDir.resolve("pickups.json");

        try {
            boolean existed = Files.isDirectory(storageDir);
            PrivateFiles.createDirectory(storageDir);
            if (logger != null) logger.info((existed ? "Using" : "Created") + " storage directory: " + storageDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create storage directory " + storageDir + " with owner-only permissions", e);
        }

        this.masterKey = loadOrCreateMasterKey();
        loadTokens();
        // pickups persisted in autogen
        loadPickups();
        this.sessionsFile = storageDir.resolve("sessions.json");
        this.sessionsJournal = storageDir.resolve("sessions.journal");
        loadSessions();

        // start periodic sweep to remove expired pickups every 5 minutes
        try {
            sweepExecutor.scheduleAtFixedRate(() -> {
                try { sweepExpiredPickups(); } catch (Exception e) { if (logger != null) logger.warn("Pickup sweep failed: " + e.getMessage()); }
            }, 300, 300, TimeUnit.SECONDS);
            // sweep expired nonces more frequently to keep cache small
            sweepExecutor.scheduleAtFixedRate(() -> {
                try { sweepExpiredNonces(); } catch (Exception e) { if (logger != null) logger.warn("Nonce sweep failed: " + e.getMessage()); }
            }, 60, 60, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    public void setDebug(boolean enabled) { this.debugEnabled = enabled; }

    private byte[] loadOrCreateMasterKey() {
        Path mk = storageDir.resolve("master.key");
        try {
            if (Files.exists(mk)) {
                PrivateFiles.createFile(mk); // restricts the existing file
                byte[] b = Files.readAllBytes(mk);
                if (b.length < 32) {
                    throw new IllegalStateException(mk + " is damaged (" + b.length + " bytes instead of 32). Restore it from a backup, or delete it"
                            + " and rotate every token");
                }
                return b;
            }
            byte[] b = new byte[32];
            new java.security.SecureRandom().nextBytes(b);
            PrivateFiles.write(mk, b);
            if (logger != null) logger.info("Generated master key: " + mk);
            return b;
        } catch (IOException e) {
            throw new RuntimeException("Failed to load/create master key", e);
        }
    }

    private static Path findAutogenStorageDir(Path configDir) {
        // Prefer a storage directory inside the configured runtime config directory.
        if (configDir != null) {
            try {
                return configDir.resolve("storage");
            } catch (Exception ignored) {}
        }
        // If no configDir is available, fall back to a safe local `./storage` directory
        // relative to the current working directory. Do NOT search parent or host
        // absolute paths which could be writable by an untrusted actor.
        try {
            return Path.of(".").toAbsolutePath().resolve("storage");
        } catch (Exception e) {
            return Path.of(".");
        }
    }

    /** Reads a JSON map, creating the file when missing. A damaged file is kept as {@code <name>.damaged}. */
    private <T> Map<String, T> readMap(Path file, Type type) {
        try {
            if (!Files.exists(file)) {
                PrivateFiles.write(file, "{}".getBytes(StandardCharsets.UTF_8));
                if (logger != null) logger.info("Created " + file);
                return Map.of();
            }
            PrivateFiles.createFile(file); // restricts the existing file
            Map<String, T> loaded = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), type);
            if (loaded == null) return Map.of();
            loaded.values().removeIf(java.util.Objects::isNull);
            return loaded;
        } catch (IOException | RuntimeException e) {
            if (logger != null) logger.error("Failed to load " + file + ": " + e.getMessage());
            try {
                // The next save would replace it.
                PrivateFiles.write(file.resolveSibling(file.getFileName() + ".damaged"), Files.readAllBytes(file));
            } catch (IOException ignored) {
                // nothing left to keep
            }
            return Map.of();
        }
    }

    private void loadTokens() {
        tokens.putAll(this.<Token>readMap(tokensFile, new TypeToken<Map<String, Token>>(){}.getType()));
        if (logger != null) logger.info("Loaded " + tokens.size() + " tokens from: " + tokensFile);
    }

    // --- replay cache: sessions.json is a snapshot, sessions.journal the nonces since then ----

    private void loadSessions() {
        nonceExpiries.putAll(this.<Long>readMap(sessionsFile, new TypeToken<Map<String, Long>>(){}.getType()));
        try {
            PrivateFiles.createFile(sessionsJournal);
            for (String line : Files.readAllLines(sessionsJournal, StandardCharsets.UTF_8)) {
                int space = line.indexOf(' ');
                try {
                    if (space > 0) nonceExpiries.put(line.substring(space + 1), Long.parseLong(line.substring(0, space)));
                } catch (NumberFormatException ignored) {
                    // the last line of a server that crashed
                }
            }
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to load " + sessionsJournal + ": " + e.getMessage());
        }
        if (logger != null) logger.info("Loaded " + nonceExpiries.size() + " nonce sessions from: " + sessionsFile);
    }

    private void appendNonce(String key, long expiry) {
        synchronized (sessionsLock) {
            try {
                Files.writeString(sessionsJournal, expiry + " " + key + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                if (logger != null) logger.warn("Failed to save a nonce, replay protection would not survive a restart: " + e.getMessage());
            }
        }
    }

    private void sweepExpiredNonces() {
        long now = Instant.now().getEpochSecond();
        if (!nonceExpiries.values().removeIf(expiry -> expiry < now)) return;
        synchronized (sessionsLock) {
            try {
                PrivateFiles.write(sessionsFile, GSON.toJson(nonceExpiries).getBytes(StandardCharsets.UTF_8));
                Files.write(sessionsJournal, new byte[0], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                if (logger != null) logger.warn("Failed to persist sessions: " + e.getMessage());
            }
        }
        if (logger != null && debugEnabled) logger.debug("Swept expired nonce sessions");
    }

    /**
     * How long after its timestamp a request's nonce is remembered. At least the default window,
     * also when a shorter one is set: after a restart nobody knows what the window was before,
     * and {@link #setAllowedSkewSeconds} assumes the default.
     */
    private static long retention(long skewSeconds) {
        return Math.max(skewSeconds, DEFAULT_SKEW_SECONDS);
    }

    /**
     * Changes the accepted clock difference. A wider window must not accept requests again whose
     * nonces were already forgotten, so whatever was too old until now stays too old. That none
     * is remembered proves nothing: they are forgotten on schedule.
     */
    public synchronized void setAllowedSkewSeconds(long seconds) {
        if (seconds <= 0L || seconds == allowedSkewSeconds) return;
        if (seconds > allowedSkewSeconds) {
            notBefore = Math.max(notBefore, Instant.now().getEpochSecond() - allowedSkewSeconds);
            long longer = retention(seconds) - retention(allowedSkewSeconds);
            if (longer > 0L) nonceExpiries.replaceAll((key, expiry) -> expiry + longer);
        }
        allowedSkewSeconds = seconds;
    }

    // pickups: temporary records storing plaintext secrets until consumed or expired
    public static final class PickupRecord {
        public String pickupId;
        public String passkey;
        public String tokenId;
        public String secret; // plaintext, short-lived
        public long expiresAt;
    }

    private final Map<String, PickupRecord> pickups = new ConcurrentHashMap<>();

    // Nonce replay cache: maps tokenId:nonce -> expiryEpochSeconds
    private final ConcurrentHashMap<String, Long> nonceExpiries = new ConcurrentHashMap<>();
    private final Path sessionsFile;
    private final Path sessionsJournal;
    private final Object sessionsLock = new Object();
    public static final long DEFAULT_SKEW_SECONDS = 300L;
    private volatile long allowedSkewSeconds = DEFAULT_SKEW_SECONDS;
    /** Requests signed before this are too old whatever the window is, see {@link #setAllowedSkewSeconds}. */
    private volatile long notBefore = 0L;

    private void loadPickups() {
        pickups.putAll(this.<PickupRecord>readMap(pickupsFile, new TypeToken<Map<String, PickupRecord>>(){}.getType()));
        sweepExpiredPickups();
    }

    public void shutdown() {
        try { sweepExecutor.shutdownNow(); } catch (Exception ignored) {}
    }

    private synchronized void sweepExpiredPickups() {
        long now = Instant.now().getEpochSecond();
        boolean removedAny = false;
        Iterator<Map.Entry<String, PickupRecord>> it = pickups.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, PickupRecord> e = it.next();
            PickupRecord pr = e.getValue();
            if (pr.expiresAt < now) {
                it.remove();
                removedAny = true;
            }
        }
        if (removedAny) {
            persistPickups();
            if (logger != null) logger.info("Swept expired pickup records");
        }
    }

    private synchronized void persistPickups() {
        try {
            PrivateFiles.write(pickupsFile, GSON.toJson(pickups).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            if (logger != null) logger.warn("Failed to persist pickups: " + e.getMessage());
        }
    }

    /** @throws IllegalStateException the change is active, but would be lost with a restart */
    private synchronized void persistTokens() {
        try {
            PrivateFiles.write(tokensFile, GSON.toJson(tokens).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("the change is active now but was NOT saved, and a restart would undo it: cannot write " + tokensFile + " (" + e + ")", e);
        }
    }

    public boolean verifyHmac(String tokenId, String timestampStr, String nonce, String signature, String method, String path, String canonicalBody, long allowedSkewSeconds) {
        VerifyResult vr = verifyHmacDetailed(tokenId, timestampStr, nonce, signature, method, path, canonicalBody, allowedSkewSeconds);
        return vr == VerifyResult.OK;
    }

    public enum VerifyResult {
        OK,
        NO_TOKEN,
        REVOKED,
        EXPIRED,
        BAD_TIMESTAMP,
        NONCE_REPLAY,
        BAD_SIGNATURE,
        INTERNAL_ERROR
    }

    /**
     * {@link #verifySignature} followed by {@link #commit}.
     */
    public VerifyResult verifyHmacDetailed(String tokenId, String timestampStr, String nonce, String signature, String method, String path, String canonicalBody, long allowedSkewSeconds) {
        String signed = (method == null ? "" : method.trim().toUpperCase(java.util.Locale.ROOT)) + "\n" + normalizePath(path) + "\n" + timestampStr + "\n" + nonce
                + "\n" + (canonicalBody == null ? "" : canonicalBody);
        VerifyResult result = verifySignature(tokenId, timestampStr, nonce, signature, signed, allowedSkewSeconds);
        return result == VerifyResult.OK ? commit(tokenId, timestampStr, nonce, allowedSkewSeconds) : result;
    }

    /** Longest accepted {@code X-Auth-Nonce} and {@code X-Auth-Id}: both are kept in memory. */
    public static final int MAX_NONCE_LENGTH = 128;
    public static final int MAX_ID_LENGTH = 128;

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
     * @param signed the string the client signed
     */
    public VerifyResult verifySignature(String tokenId, String timestampStr, String nonce, String signature, String signed, long allowedSkewSeconds) {
        try {
            long now = Instant.now().getEpochSecond();
            long ts;
            try {
                ts = Long.parseLong(timestampStr == null ? "" : timestampStr.trim());
            } catch (NumberFormatException e) {
                return VerifyResult.BAD_TIMESTAMP;
            }
            long skew = allowedSkewSeconds > 0 ? allowedSkewSeconds : this.allowedSkewSeconds;
            if (ts < now - skew || ts > now + skew || ts < notBefore) return VerifyResult.BAD_TIMESTAMP;

            if (tokenId == null || signature == null || nonce == null || nonce.isBlank() || nonce.length() > MAX_NONCE_LENGTH) return VerifyResult.NO_TOKEN;
            Token tk = tokens.get(tokenId);
            // An unknown token costs the same work as a known one.
            byte[] key = tk == null ? deriveTokenKey("", "00") : deriveTokenKey(tk.id, tk.salt);
            boolean match = constantTimeEqualsHex(hmacHex(key, signed), signature) && tk != null;
            if (tk != null && logger != null && debugEnabled) {
                // Non-secret diagnostics only, at a dedicated level distinct from DEBUG.
                String text = signed.length() > 512 ? signed.substring(0, 512) + "..." : signed;
                logger.debug("[HMAC] tokenId=" + tokenId + " match=" + match + " signed_string=" + text.replace("\n", "\\n"));
            }
            return match ? VerifyResult.OK : tk == null ? VerifyResult.NO_TOKEN : VerifyResult.BAD_SIGNATURE;
        } catch (Exception e) {
            if (logger != null) logger.error("HMAC verification error: " + e.getMessage());
            return VerifyResult.INTERNAL_ERROR;
        }
    }

    /**
     * Accepts an authentic request ({@link #verifySignature} returned OK) once: a token that is
     * revoked or expired is refused, then the nonce is recorded. So only requests with a usable
     * token are stored, and forged ones can't burn a nonce.
     */
    public VerifyResult commit(String tokenId, String timestampStr, String nonce, long allowedSkewSeconds) {
        Token tk = tokens.get(tokenId);
        if (tk == null) return VerifyResult.NO_TOKEN;
        if (tk.revoked) return VerifyResult.REVOKED;
        if (isExpired(tk)) return VerifyResult.EXPIRED;
        long expiry = Long.parseLong(timestampStr.trim()) + retention(allowedSkewSeconds > 0 ? allowedSkewSeconds : this.allowedSkewSeconds);
        String key = tokenId + ":" + nonce;
        if (nonceExpiries.putIfAbsent(key, expiry) != null) return VerifyResult.NONCE_REPLAY;
        appendNonce(key, expiry);
        return VerifyResult.OK;
    }

    private static boolean isExpired(Token t) {
        return t.expiry > 0L && Instant.now().getEpochSecond() > t.expiry;
    }

    /**
     * True while the token is the same one with the same secret ({@code salt}), not revoked and
     * not expired. For requests that outlive their authentication (streams).
     */
    public boolean isUsable(String tokenId, String salt) {
        Token t = tokens.get(tokenId);
        return t != null && !t.revoked && !isExpired(t) && java.util.Objects.equals(t.salt, salt);
    }

    public static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    public boolean hasToken(String id) { return tokens.containsKey(id); }

    public static final class Token {
        public String id;
        public String salt;
        public boolean revoked = false;
        public java.util.List<String> permissions = new java.util.ArrayList<>();
        public String policyId;
        public long createdAt = 0L;
        public long expiry = 0L;
    }

    public Token createToken(String id, List<String> permissions) {
        return createToken(id, permissions, 0L);
    }

    /** 100 years; a larger number would overflow into one that means "never". */
    public static final long MAX_EXPIRY_SECONDS = 100L * 366 * 86_400;

    public synchronized Token createToken(String id, List<String> permissions, long expirySeconds) {
        if (expirySeconds < 0L || expirySeconds > MAX_EXPIRY_SECONDS) throw new IllegalArgumentException("invalid expiry: " + expirySeconds);
        String effectiveId = id != null && !id.isBlank() ? id : java.util.UUID.randomUUID().toString().replaceAll("-", "");
        if (effectiveId.length() > MAX_ID_LENGTH || !effectiveId.equals(effectiveId.trim()) || effectiveId.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
            throw new IllegalArgumentException("a token id is at most " + MAX_ID_LENGTH + " printable ASCII characters");
        }
        // enforce uniqueness: do not allow creating a token with an id that
        // already exists or that is pending pickup
        if (effectiveId != null && tokens.containsKey(effectiveId)) {
            if (logger != null) logger.warn("Create token failed: id already exists: " + effectiveId);
            return null;
        }
        for (PickupRecord pr : pickups.values()) {
            if (pr != null && pr.tokenId != null && pr.tokenId.equals(effectiveId)) {
                if (logger != null) logger.warn("Create token failed: id already pending pickup: " + effectiveId);
                return null;
            }
        }
        byte[] salt = new byte[16];
        new java.security.SecureRandom().nextBytes(salt);
        String saltHex = bytesToHex(salt);

        Token t = new Token();
        t.id = effectiveId;
        t.salt = saltHex;
        t.revoked = false;
        t.createdAt = Instant.now().getEpochSecond();
        if (expirySeconds > 0L) {
            t.expiry = t.createdAt + expirySeconds;
        } else {
            t.expiry = 0L;
        }
        if (permissions != null) {
            t.permissions = new java.util.ArrayList<>(permissions);
        }

        tokens.put(effectiveId, t);
        try {
            persistTokens();
        } catch (IllegalStateException e) {
            tokens.remove(effectiveId);
            throw new IllegalStateException("the token was not created: cannot write " + tokensFile, e);
        }
        return t;
    }

    public Token createToken(List<String> permissions) {
        return createToken(null, permissions, 0L);
    }

    /**
     * Attach an external policy id (from policies.yaml) to a runtime token and persist.
     */
    public synchronized void setTokenPolicyId(String tokenId, String policyId) {
        if (tokenId == null || tokenId.isBlank()) return;
        Token t = tokens.get(tokenId);
        if (t == null) return;
        t.policyId = policyId;
        persistTokens();
    }

    public synchronized void persistTokenPolicyState(String tokenId, List<String> permissions) {
        Token t = tokens.get(tokenId);
        if (t == null) return;
        t.permissions = permissions == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(permissions);
        persistTokens();
    }

    public synchronized boolean revokeToken(String id) {
        Token t = tokens.get(id);
        if (t == null) return false;
        t.revoked = true;
        persistTokens();
        return true;
    }

    public synchronized boolean removeToken(String id) {
        Token t = tokens.remove(id);
        if (t == null) return false;
        persistTokens();
        return true;
    }

    /** Gives an active token a new secret; its expiry stays. Null for an unknown, revoked or expired token. */
    public synchronized Token rotateToken(String id) {
        Token t = tokens.get(id);
        if (t == null || t.revoked || isExpired(t)) return null;
        byte[] salt = new byte[16];
        new java.security.SecureRandom().nextBytes(salt);
        t.salt = bytesToHex(salt);
        persistTokens();
        return t;
    }

    public synchronized IssueResult rotateTokenWithPickup(String id, int pickupTtlSeconds) {
        Token t = rotateToken(id);
        if (t == null) return null;
        byte[] key = deriveTokenKey(t.id, t.salt);
        String secret = bytesToHex(key);
        String pickupId = java.util.UUID.randomUUID().toString();
        String passkey = generatePickupPasskey();
        PickupRecord pr = new PickupRecord();
        pr.pickupId = pickupId;
        pr.passkey = passkey;
        pr.tokenId = t.id;
        pr.secret = secret;
        pr.expiresAt = Instant.now().getEpochSecond() + Math.max(60, pickupTtlSeconds);
        pickups.put(pickupId, pr);
        persistPickups();
        IssueResult r = new IssueResult();
        r.pickupId = pickupId;
        r.passkey = passkey;
        r.tokenId = t.id;
        return r;
    }

    public Map<String, Token> listTokens() {
        return Collections.unmodifiableMap(tokens);
    }

    public byte[] deriveTokenKey(String tokenId, String saltHex) {
        byte[] saltBytes = saltHex == null ? null : hexToBytes(saltHex);
        return hkdfExpand(hkdfExtract(masterKey, saltBytes), (tokenId).getBytes(StandardCharsets.UTF_8), 32);
    }

    private static byte[] hkdfExtract(byte[] ikm, byte[] salt) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(salt == null ? new byte[32] : salt, "HmacSHA256"));
            return mac.doFinal(ikm);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] hkdfExpand(byte[] prk, byte[] info, int len) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"));
            byte[] result = new byte[len];
            byte[] t = new byte[0];
            int loc = 0;
            int i = 1;
            while (loc < len) {
                mac.update(t);
                mac.update(info);
                mac.update((byte) i);
                t = mac.doFinal();
                int copy = Math.min(t.length, len - loc);
                System.arraycopy(t, 0, result, loc, copy);
                loc += copy;
                i++;
            }
            return result;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] hexToBytes(String s) {
        int len = s.length();
        byte[] data = new byte[len/2];
        for (int i = 0; i < len; i += 2) data[i/2] = (byte) ((Character.digit(s.charAt(i), 16) << 4) + Character.digit(s.charAt(i+1), 16));
        return data;
    }

    // Issue a token and create a temporary pickup record that contains the plaintext secret.
    // Returns pickupId (UUID string) or null on failure.
    public static final class IssueResult {
        public String pickupId;
        public String passkey;
        public String tokenId;
    }

    private static String generatePickupPasskey() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return bytesToHex(bytes);
    }

    public synchronized IssueResult issueTokenWithPickup(String id, List<String> permissions, int pickupTtlSeconds) {
        return issueTokenWithPickup(id, 0L, permissions, pickupTtlSeconds);
    }

    public synchronized IssueResult issueTokenWithPickup(String id, long expirySeconds, List<String> permissions, int pickupTtlSeconds) {
        Token t = createToken(id, permissions, expirySeconds);
        if (t == null) return null;
        // derive token secret (plaintext) from master key and salt/token id
        byte[] key = deriveTokenKey(t.id, t.salt);
        String secret = bytesToHex(key);

        // generate pickup id and a high-entropy passkey required to retrieve the secret
        String pickupId = java.util.UUID.randomUUID().toString();
        String passkey = generatePickupPasskey();
        PickupRecord pr = new PickupRecord();
        pr.pickupId = pickupId;
        pr.passkey = passkey;
        pr.tokenId = t.id;
        pr.secret = secret;
        pr.expiresAt = Instant.now().getEpochSecond() + Math.max(60, pickupTtlSeconds);
        pickups.put(pickupId, pr);
        persistPickups();
        IssueResult r = new IssueResult();
        r.pickupId = pickupId;
        r.passkey = passkey;
        r.tokenId = t.id;
        return r;
    }

    public synchronized IssueResult issueTokenWithPickup(String id, int expirySeconds, List<String> permissions, int pickupTtlSeconds) {
        return issueTokenWithPickup(id, (long) expirySeconds, permissions, pickupTtlSeconds);
    }

    // Retrieve and consume a pickup record atomically. Returns null if not found or expired.
    public synchronized PickupRecord consumePickup(String pickupId) {
        return consumePickup(pickupId, null);
    }

    public synchronized PickupRecord consumePickup(String pickupId, String passkey) {
        PickupRecord pr = pickups.get(pickupId);
        if (pr == null) return null;
        if (passkey == null || passkey.isBlank() || pr.passkey == null
                || !MessageDigest.isEqual(passkey.getBytes(StandardCharsets.UTF_8), pr.passkey.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        long now = Instant.now().getEpochSecond();
        if (pr.expiresAt < now) {
            pickups.remove(pickupId);
            persistPickups();
            return null;
        }
        pickups.remove(pickupId);
        persistPickups();
        return pr;
    }
}

