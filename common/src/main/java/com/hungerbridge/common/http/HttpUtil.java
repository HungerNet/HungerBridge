package com.hungerbridge.common.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.SecurityConfig;
import com.hungerbridge.common.TokensConfig;
import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.RateLimits;
import com.hungerbridge.common.security.RequestSigning;
import com.hungerbridge.common.security.TokenManager;
import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Request/response helpers shared by all endpoints: body parsing, HMAC authentication,
 * rate limiting, ACL checks and JSON responses.
 *
 * <p>Error bodies are {@code {"ok":false,"error":"<code>","message":"<text>"}} plus an
 * optional machine-readable {@code "reason"}.
 */
public final class HttpUtil {

    /**
     * The largest body an endpoint has a use for: the 32768 characters of a log message, each
     * written as a six-byte escape, and the other fields. Bodies are read before the signature
     * can be checked, so this is what anyone may make the server hold.
     */
    public static final int MAX_REQUEST_BODY_BYTES = 256 * 1024;
    /** A longer body is read up to here without being kept, so that its sender gets to see the 413. */
    private static final int MAX_DISCARDED_BODY_BYTES = 1024 * 1024;
    /** Endpoints take one flat object with a few fields. */
    static final int MAX_BODY_VALUES = 64;
    static final int MAX_BODY_DEPTH = 8;
    /** Of the query, which is decoded, sorted and encoded again before the signature can be checked. */
    static final int MAX_QUERY_CHARS = 4096;
    static final int MAX_QUERY_PARAMETERS = 64;
    /** Addresses of {@code client-ip-header} that are looked at, from the right. */
    private static final int MAX_PROXIES = 32;
    /** The message of a 403 by the IP filter. */
    public static final String IP_NOT_ALLOWED = "Remote IP not allowed by policy";

    private HttpUtil() {}

    // ------------------------------------------------------------------------------------
    // Exceptions
    // ------------------------------------------------------------------------------------

    /** Malformed or invalid request → HTTP 400. */
    public static class BadRequestException extends IOException {
        public BadRequestException(String message) { super(message); }
    }

    /** Body larger than {@link #MAX_REQUEST_BODY_BYTES} → HTTP 413. */
    public static final class PayloadTooLargeException extends IOException {
        public PayloadTooLargeException(String message) { super(message); }
    }

    /**
     * The connection broke while the response was written. Not worth a line in the server's
     * console: whoever breaks connections could fill it, without any credentials.
     */
    static final class ClientGoneException extends IOException {
        ClientGoneException(IOException cause) { super(cause); }
    }

    // ------------------------------------------------------------------------------------
    // Rate limiting (token buckets keyed by IP / token / pickup)
    // ------------------------------------------------------------------------------------

    static final class TokenBucket {
        final int burst;
        final double refillPerNano;
        double tokens;
        long lastRefillNanos;

        TokenBucket(int burst, int rps) {
            this.burst = Math.max(1, burst);
            this.refillPerNano = Math.max(0.0, rps) / 1_000_000_000.0;
            this.tokens = this.burst;
            this.lastRefillNanos = System.nanoTime();
        }

        private void refill(long now) {
            tokens = Math.min(burst, tokens + Math.max(0L, now - lastRefillNanos) * refillPerNano);
            lastRefillNanos = now;
        }

        /** Then it is like a new one, and can be forgotten. */
        synchronized boolean isFull(long now) {
            refill(now);
            return tokens >= burst;
        }

        synchronized Taken tryConsume() {
            refill(System.nanoTime());
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return new Taken(0L, burst, (int) tokens, seconds(burst - tokens));
            }
            return new Taken(refillPerNano <= 0.0 ? 60L : Math.max(1L, seconds(1.0 - tokens)), burst, 0, seconds(burst - tokens));
        }

        /** Until there are so many tokens more. */
        private long seconds(double missing) {
            return refillPerNano <= 0.0 ? 60L : (long) Math.ceil(missing / refillPerNano / 1_000_000_000.0);
        }
    }

    /**
     * What came of a request at a limit.
     *
     * @param waitSeconds seconds until there is room for one; 0 = this one was let through
     * @param burst     how many the limit allows at once, 0 = there is no limit
     * @param remaining how many more it allows right now
     * @param reset     seconds until it allows {@code burst} again
     */
    record Taken(long waitSeconds, int burst, int remaining, long reset) {
        static final Taken UNLIMITED = new Taken(0L, 0, 0, 0L);
    }

    private static final ConcurrentHashMap<String, TokenBucket> BUCKETS = new ConcurrentHashMap<>();
    private static final long BUCKET_SWEEP_NANOS = 60L * 1_000_000_000L;
    private static final AtomicLong LAST_SWEEP = new AtomicLong(System.nanoTime());

    /**
     * Consumes one token if there is one. {@code id}
     * must be short and hard to vary (an address, an <i>authenticated</i> token): every id
     * takes memory until its bucket has filled up again.
     */
    private static Taken consume(String kind, String id, RateLimits.Bucket cfg) {
        if (cfg == null || cfg.burst() <= 0 || cfg.rps() <= 0 || id == null) return Taken.UNLIMITED;
        long now = System.nanoTime();
        long last = LAST_SWEEP.get();
        if (now - last > BUCKET_SWEEP_NANOS && LAST_SWEEP.compareAndSet(last, now)) {
            BUCKETS.values().removeIf(b -> b.isFull(now));
        }
        // settings are part of the key so a config reload takes effect immediately
        String key = kind + ':' + id + ':' + cfg.burst() + '/' + cfg.rps();
        return BUCKETS.computeIfAbsent(key, k -> new TokenBucket(cfg.burst(), cfg.rps())).tryConsume();
    }

    /** Clears all rate-limit state (tests, config reload). */
    public static void resetRateLimits() {
        BUCKETS.clear();
    }

    /** The client's address: the connection's peer, or who a trusted proxy says it is. */
    public static String remoteIp(HttpExchange ex) {
        String resolved = RequestState.of(ex).remoteIp;
        return resolved != null ? resolved : peerIp(ex);
    }

    static String peerIp(HttpExchange ex) {
        return ex.getRemoteAddress() != null && ex.getRemoteAddress().getAddress() != null
                ? ex.getRemoteAddress().getAddress().getHostAddress()
                : "unknown";
    }

    /**
     * Resolves the client's address. Only a peer listed in {@code trusted-proxies} can name
     * another one: the right-most address in {@code client-ip-header} that is not a trusted
     * proxy itself (everything left of it is what the client claimed). A header that is not a
     * list of addresses, or a very long one, gives {@code "unknown"}, which no IP filter lets
     * through.
     */
    public static String resolveRemoteIp(HttpExchange ex, Config config) {
        String peer = peerIp(ex);
        if (config == null) return peer;
        SecurityConfig security = RequestState.of(ex).rules(config).security();
        if (!IpMatcher.matchesAny(security.trustedProxies(), peer)) return peer;
        List<String> values = ex.getRequestHeaders().get(security.clientIpHeader());
        if (values == null || values.isEmpty()) return peer;
        String[] hops = String.join(",", values).split(",", -1);
        String client = peer;
        for (int i = hops.length - 1; i >= 0; i--) {
            client = withoutPort(hops[i].trim());
            if (hops.length - i > MAX_PROXIES || !IpMatcher.isAddress(client)) return "unknown";
            if (!IpMatcher.matchesAny(security.trustedProxies(), client)) return client;
        }
        return client;
    }

    private static String withoutPort(String address) {
        if (address.startsWith("[")) {
            int end = address.indexOf(']');
            return end > 0 ? address.substring(1, end) : address;
        }
        int colon = address.indexOf(':');
        return colon > 0 && colon == address.lastIndexOf(':') && address.indexOf('.') > 0 ? address.substring(0, colon) : address;
    }

    /**
     * The per-address limit, consumed exactly once per request and before its body is read.
     * Writes the 429 response itself; returns {@code true} if the request may proceed.
     */
    public static boolean allowAddress(HttpExchange ex, Config config) throws IOException {
        return config == null || allow(ex, consume("ip", IpMatcher.client(remoteIp(ex)), rateLimits(ex, config).perIp()));
    }

    /** The additional limit of {@code /pickup}; like {@link #allowAddress}. */
    public static boolean allowPickup(HttpExchange ex, Config config) throws IOException {
        return config == null || allow(ex, consume("pickup", IpMatcher.client(remoteIp(ex)), rateLimits(ex, config).pickup()));
    }

    private static RateLimits rateLimits(HttpExchange ex, Config config) {
        return RequestState.of(ex).rules(config).security().rateLimits();
    }

    private static boolean allow(HttpExchange ex, Taken taken) throws IOException {
        if (taken.waitSeconds() == 0L) return true;
        writeRateLimited(ex, taken.waitSeconds());
        return false;
    }

    private static void writeRateLimited(HttpExchange ex, long retryAfterSeconds) throws IOException {
        ex.getResponseHeaders().set("Retry-After", Long.toString(retryAfterSeconds));
        error(ex, 429, "rate_limited", "Rate limit exceeded; retry after " + retryAfterSeconds + "s", null, null);
    }

    // ------------------------------------------------------------------------------------
    // Authentication
    // ------------------------------------------------------------------------------------

    public static final class AuthResult {
        public boolean ok;
        public int status = 401;
        public String error = "unauthorized";
        public String reason;
        public long retryAfterSeconds;
        public String tokenId;
        public TokenManager.Token token;

        static AuthResult fail(int status, String error, String reason) {
            AuthResult r = new AuthResult();
            r.status = status;
            r.error = error;
            r.reason = reason;
            return r;
        }
    }

    /** Whether every authentication header is there. Checked before the body is read. */
    public static boolean hasCredentials(HttpExchange ex) {
        for (String name : List.of("X-Auth-Id", "X-Auth-Timestamp", "X-Auth-Nonce", "X-Auth-Signature")) {
            if (isBlank(ex.getRequestHeaders().getFirst(name))) return false;
        }
        return true;
    }

    /**
     * Refuses a query that no endpoint has a use for, before {@link #authenticate} works on it.
     *
     * @throws BadRequestException more than {@link #MAX_QUERY_CHARS} characters or
     *                             {@link #MAX_QUERY_PARAMETERS} parameters
     */
    static void requireShortQuery(HttpExchange ex) throws BadRequestException {
        String query = ex.getRequestURI().getRawQuery();
        if (query == null || query.length() <= MAX_QUERY_CHARS && query.chars().filter(c -> c == '&').count() < MAX_QUERY_PARAMETERS) return;
        throw new BadRequestException("The query must have at most " + MAX_QUERY_CHARS + " characters and " + MAX_QUERY_PARAMETERS + " parameters");
    }

    /** The query's parameters, decoded. Of a repeated one, the last in the order that is signed counts. */
    public static Map<String, String> queryParameters(HttpExchange ex) {
        Map<String, String> parameters = new LinkedHashMap<>();
        RequestSigning.queryParameters(ex.getRequestURI().getRawQuery()).forEach(p -> parameters.put(p.getKey(), p.getValue()));
        return parameters;
    }

    /**
     * Verifies the request's signature. {@code path} is the endpoint's path and {@code body}
     * the already parsed JSON body (null for GET). Does not write a response; see
     * {@link #writeAuthFailure}.
     *
     * <p>Everything about the token counts only now that its name is proven. The per-token limit
     * applies <i>after</i> the signature and the nonce are checked, so that nobody can use up a
     * token's requests by naming it or by repeating one of them, and <i>before</i> the nonce is
     * stored, so that a throttled request can be retried unchanged.
     */
    public static AuthResult authenticate(HttpExchange ex, Config config, String path, JsonObject body) {
        TokenManager tm = config == null ? null : config.getTokenManager();
        if (tm == null) return AuthResult.fail(503, "unavailable", "token_manager_unavailable");
        if (!hasCredentials(ex)) return AuthResult.fail(401, "unauthorized", "missing_credentials");

        String tokenId = ex.getRequestHeaders().getFirst("X-Auth-Id");
        String timestamp = ex.getRequestHeaders().getFirst("X-Auth-Timestamp");
        String nonce = ex.getRequestHeaders().getFirst("X-Auth-Nonce");
        String signature = ex.getRequestHeaders().getFirst("X-Auth-Signature");
        String version = ex.getRequestHeaders().getFirst("X-Auth-Version");
        // The IP filter saw the request before its body, which can take seconds to arrive.
        RequestState state = RequestState.of(ex);
        boolean reloaded = state.renewRules(config);
        Config.Rules rules = state.rules(config);
        if (reloaded) {
            state.remoteIp = resolveRemoteIp(ex, config);
            if (!rules.allowsAddress(state.remoteIp)) return AuthResult.fail(403, "forbidden", "ip_not_allowed");
        }
        boolean signsQuery = version != null && "2".equals(version.trim());
        if (version != null && !signsQuery && !"1".equals(version.trim())) return AuthResult.fail(401, "unauthorized", "auth_version_unsupported");
        if (!signsQuery && rules.security().minAuthVersion() > 1) return AuthResult.fail(401, "unauthorized", "auth_version_too_old");

        String rawQuery = ex.getRequestURI().getRawQuery();
        String query = "";
        if (!signsQuery) {
            // Version 1 doesn't sign the query, so anyone on the way could have added or changed it.
            if (rawQuery != null && !rawQuery.isEmpty()) return AuthResult.fail(401, "unauthorized", "query_not_signed");
        } else {
            try {
                query = RequestSigning.canonicalQuery(rawQuery) + "\n";
            } catch (IllegalArgumentException e) {
                return AuthResult.fail(401, "unauthorized", "invalid_credentials");
            }
        }
        String signed = ex.getRequestMethod().toUpperCase(java.util.Locale.ROOT) + "\n" + path + "\n" + query + timestamp + "\n" + nonce + "\n"
                + (body == null ? "" : RequestSigning.canonicalizeJson(body));
        TokenManager.Token token = tm.listTokens().get(tokenId);
        TokenManager.Signature signedBy = tm.verify(tokenId, timestamp, nonce, signature, signed, 0L);
        String salt = signedBy.salt();
        TokenManager.VerifyResult vr = signedBy.result();
        if (vr == TokenManager.VerifyResult.OK) vr = tm.check(tokenId, salt, nonce);
        if (vr == TokenManager.VerifyResult.OK) {
            TokensConfig.TokenPolicy policy = policy(token, rules);
            if (policy != null && !policy.allowsAddress(token, remoteIp(ex))) {
                return refuse(ex, tokenId, AuthResult.fail(403, "forbidden", "ip_not_allowed_for_token"));
            }
            Taken taken = consume("token", limitId(token, rules), rateLimit(token, rules));
            if (taken.burst() > 0) {
                ex.getResponseHeaders().set("X-RateLimit-Limit", Integer.toString(taken.burst()));
                ex.getResponseHeaders().set("X-RateLimit-Remaining", Integer.toString(taken.remaining()));
                ex.getResponseHeaders().set("X-RateLimit-Reset", Long.toString(taken.reset()));
            }
            if (taken.waitSeconds() > 0L) {
                tm.used(tokenId, false);
                AuthResult r = AuthResult.fail(429, "rate_limited", null);
                r.retryAfterSeconds = taken.waitSeconds();
                return refuse(ex, tokenId, r);
            }
            vr = tm.commit(tokenId, salt, timestamp, nonce, 0L, limitId(token, rules));
        }
        switch (vr) {
            case OK:
                break;
            case BAD_TIMESTAMP:
                return AuthResult.fail(401, "unauthorized", "timestamp_out_of_range");
            case NONCE_REPLAY: // whoever sent it need not hold the secret
                return AuthResult.fail(401, "unauthorized", "nonce_replay");
            case TOO_MANY: {
                AuthResult r = AuthResult.fail(429, "rate_limited", null);
                r.retryAfterSeconds = 60L; // the older ones are forgotten once a minute
                return refuse(ex, tokenId, r);
            }
            case REVOKED:
                return refuse(ex, tokenId, AuthResult.fail(401, "unauthorized", "token_revoked"));
            case EXPIRED:
                return refuse(ex, tokenId, AuthResult.fail(401, "unauthorized", "token_expired"));
            case INTERNAL_ERROR:
                return AuthResult.fail(500, "internal_error", null);
            default: // NO_TOKEN, BAD_SIGNATURE: indistinguishable on purpose
                return AuthResult.fail(401, "unauthorized", "invalid_credentials");
        }

        tm.used(tokenId, true);
        state.tokenId = tokenId;
        state.token = token;
        state.salt = salt;
        AuthResult ok = new AuthResult();
        ok.ok = true;
        ok.status = 200;
        ok.error = null;
        ok.tokenId = tokenId;
        ok.token = token;
        return ok;
    }

    /** The audit log names the token of a request that it signed, also when it is refused. */
    private static AuthResult refuse(HttpExchange ex, String tokenId, AuthResult r) {
        RequestState.of(ex).refuse(tokenId, r.reason != null ? r.reason : r.error);
        return r;
    }

    public static void writeAuthFailure(HttpExchange ex, AuthResult r) throws IOException {
        if (r.status == 429) {
            writeRateLimited(ex, r.retryAfterSeconds);
            return;
        }
        String message = switch (r.status) {
            case 401 -> "Authentication required";
            case 403 -> "ip_not_allowed".equals(r.reason) ? IP_NOT_ALLOWED : "The token's policy does not allow this address";
            default -> "Authentication unavailable";
        };
        error(ex, r.status, r.error, message, null, r.reason);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ------------------------------------------------------------------------------------
    // Authorization
    // ------------------------------------------------------------------------------------

    /** The policy of {@code token}; {@code null} if it has none, or one that doesn't exist. */
    public static TokensConfig.TokenPolicy policy(TokenManager.Token token, Config.Rules rules) {
        return token == null ? null : rules.policies().getPolicy(token.policyId);
    }

    /** Whether {@code token} was created by another one and has a limit for itself, see {@code created-tokens} in policies.yaml. */
    public static boolean hasOwnLimit(TokenManager.Token token, Config.Rules rules) {
        return token.mintedBy != null && policy(token, rules) instanceof TokensConfig.TokenPolicy policy && policy.createdRateLimit != null;
    }

    /** The limit that counts for {@code token}. */
    public static RateLimits.Bucket rateLimit(TokenManager.Token token, Config.Rules rules) {
        TokensConfig.TokenPolicy policy = policy(token, rules);
        if (hasOwnLimit(token, rules)) return policy.createdRateLimit.atMost(token.rateLimit());
        return policy != null && policy.rateLimit != null ? policy.rateLimit : rules.security().rateLimits().perToken();
    }

    /** Whose requests count together with those of {@code token}: only its own, or those of the token it goes back to too. */
    public static String limitId(TokenManager.Token token, Config.Rules rules) {
        return hasOwnLimit(token, rules) ? token.id : token.limitId();
    }

    /**
     * Token permissions + policy permissions. A token that another one created has only its own, and of
     * those only what the token it goes back to still has: a change of the policy counts for both.
     * None if the token's policy does not exist: nobody
     * knows what the policy took away from it.
     */
    public static List<String> mergedPermissions(TokenManager.Token token, Config.Rules rules) {
        LinkedHashSet<String> perms = new LinkedHashSet<>();
        TokensConfig.TokenPolicy policy = policy(token, rules);
        if (token != null && policy == null && !isBlank(token.policyId)) return List.of();
        if (token != null && token.mintedBy != null) {
            if (token.ceiling != null) perms.addAll(token.ceiling);
            if (policy != null) perms.addAll(policy.permissions);
            return Permissions.intersect(token.permissions, perms);
        }
        if (token != null && token.permissions != null) perms.addAll(token.permissions);
        if (policy != null) perms.addAll(policy.permissions);
        return Permissions.normalize(perms);
    }

    /** Token authenticated for the current request (null before/without authentication). */
    public static TokenManager.Token authToken(HttpExchange ex) {
        return RequestState.of(ex).token;
    }

    /** The salt of the secret that signed the current request. */
    public static String authSalt(HttpExchange ex) {
        return RequestState.of(ex).salt;
    }

    public static String authTokenId(HttpExchange ex) {
        return RequestState.of(ex).tokenId;
    }

    public static boolean checkAcl(HttpExchange ex, Config config, String action) {
        TokenManager.Token token = authToken(ex);
        if (token == null) return false;
        // Fully-qualified nodes only (must contain a dot).
        if (action == null || action.isBlank() || !action.contains(".")) return false;
        return Permissions.matches(action, mergedPermissions(token, RequestState.of(ex).rules(config)));
    }

    /**
     * A check to repeat, with the rules of that moment, while a request goes on for longer than
     * its authentication should count (streams): the token still has the same secret, is neither
     * revoked nor expired, has {@code permission}, and the client's address is still allowed, by
     * its policy too.
     */
    public static Predicate<Config.Rules> stillAuthorized(HttpExchange ex, Config config, String permission) {
        TokenManager.Token token = authToken(ex);
        String salt = RequestState.of(ex).salt;
        String ip = remoteIp(ex);
        return rules -> {
            TokensConfig.TokenPolicy policy = policy(token, rules);
            return config.getTokenManager().isUsable(token.id, salt)
                    && (policy == null || policy.allowsAddress(token, ip))
                    && Permissions.matches(permission, mergedPermissions(token, rules))
                    && rules.allowsAddress(ip);
        };
    }

    // ------------------------------------------------------------------------------------
    // Request / response bodies
    // ------------------------------------------------------------------------------------

    /**
     * Reads the request body as a JSON object (null if empty) and caches it on the exchange.
     *
     * @throws PayloadTooLargeException body over {@link #MAX_REQUEST_BODY_BYTES}
     * @throws BadRequestException      body is incomplete, not a JSON object, or has more than
     *                                  {@link #MAX_BODY_VALUES} values or {@link #MAX_BODY_DEPTH} levels
     */
    public static JsonObject readJson(HttpExchange ex) throws PayloadTooLargeException, BadRequestException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int total = 0;
        try {
            // Not a try with resources: after an invalid chunk, the JDK's close() throws the very same
            // exception again, and adding it to itself is an IllegalArgumentException.
            InputStream in = ex.getRequestBody();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total <= MAX_REQUEST_BODY_BYTES) bytes.write(buffer, 0, read);
                else if (total > MAX_DISCARDED_BODY_BYTES) break;
            }
            in.close();
        } catch (IOException e) { // the connection broke, or a chunk is invalid
            throw new BadRequestException("Request body could not be read");
        }
        if (total > MAX_REQUEST_BODY_BYTES) {
            throw new PayloadTooLargeException("Request body exceeds " + MAX_REQUEST_BODY_BYTES + " bytes");
        }
        String body = bytes.toString(StandardCharsets.UTF_8).trim();
        if (body.isEmpty()) return null;
        JsonElement parsed;
        try {
            requireSmallShape(body);
            parsed = JsonParser.parseString(body);
        } catch (BadRequestException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new BadRequestException("Request body is not valid JSON");
        }
        if (!parsed.isJsonObject()) throw new BadRequestException("Request body must be a JSON object");
        JsonObject obj = parsed.getAsJsonObject();
        RequestState.of(ex).json = obj;
        return obj;
    }

    /**
     * Refuses a body with many or deeply nested values before anything is built from it: parsed,
     * they take a multiple of the memory of their text, and every level takes stack space.
     */
    private static void requireSmallShape(String body) throws IOException {
        JsonReader reader = new JsonReader(new StringReader(body));
        reader.setLenient(true); // what JsonParser accepts
        int values = 0;
        int depth = 0;
        while (true) {
            switch (reader.peek()) {
                case NAME -> {
                    reader.nextName();
                    continue;
                }
                case END_OBJECT -> {
                    reader.endObject();
                    depth--;
                    continue;
                }
                case END_ARRAY -> {
                    reader.endArray();
                    depth--;
                    continue;
                }
                case END_DOCUMENT -> {
                    return;
                }
                case BEGIN_OBJECT -> {
                    reader.beginObject();
                    depth++;
                }
                case BEGIN_ARRAY -> {
                    reader.beginArray();
                    depth++;
                }
                default -> reader.skipValue();
            }
            if (++values > MAX_BODY_VALUES || depth > MAX_BODY_DEPTH) {
                throw new BadRequestException("Request body must have at most " + MAX_BODY_VALUES + " values and " + MAX_BODY_DEPTH + " levels");
            }
        }
    }

    /**
     * The request's path without trailing slashes, exactly as sent. Escapes are not decoded: no
     * endpoint needs one, and a proxy in front of the bridge may filter by the path it sees.
     */
    public static String requestPath(HttpExchange ex) {
        String path = ex.getRequestURI().getRawPath();
        if (path == null || path.isEmpty()) return "/";
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        return path.substring(0, end);
    }

    public static void unknownEndpoint(HttpExchange ex, Config config) throws IOException {
        String path = requestPath(ex);
        error(ex, 404, "not_found", "Unknown endpoint: " + (path.length() > 200 ? path.substring(0, 200) + "..." : path), config);
    }

    public static boolean hasResponded(HttpExchange ex) {
        return RequestState.of(ex).responded;
    }

    /** Sends the headers of a 200 whose body has no end yet, and returns that body. */
    public static OutputStream startStream(HttpExchange ex) throws IOException {
        RequestState.of(ex).responded = true;
        try {
            ex.sendResponseHeaders(200, 0);
        } catch (IOException e) {
            throw new ClientGoneException(e);
        }
        return ex.getResponseBody();
    }

    public static void writeJson(HttpExchange ex, int status, JsonObject body) throws IOException {
        if (hasResponded(ex)) return;
        RequestState.of(ex).responded = true;
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        boolean head = "HEAD".equalsIgnoreCase(ex.getRequestMethod());
        try {
            ex.sendResponseHeaders(status, head ? -1 : bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                if (!head) out.write(bytes);
            }
        } catch (IOException e) {
            throw new ClientGoneException(e);
        }
    }

    /**
     * For what nobody expected: logs it with its causes, on one line whatever a client got into
     * them, and answers with a 500, or hangs up if there has been an answer.
     */
    public static void internalError(HttpExchange ex, Throwable e, Logger logger, Config config) throws IOException {
        StringBuilder line = new StringBuilder("Unhandled error in ").append(requestPath(ex)).append(": ").append(e);
        Throwable cause = e.getCause();
        for (int i = 0; i < 5 && cause != null; i++, cause = cause.getCause()) line.append(", caused by ").append(cause);
        if (logger != null) logger.error(line.toString().replaceAll("\\p{Cc}+", " "));
        if (hasResponded(ex)) ex.close();
        else error(ex, 500, "internal_error", "Internal server error", config);
    }

    public static void error(HttpExchange ex, int status, String err, String msg, Config config) throws IOException {
        error(ex, status, err, msg, config, null);
    }

    public static void error(HttpExchange ex, int status, String err, String msg, Config config, String reason) throws IOException {
        JsonObject body = Json.obj("ok", false, "error", err, "message", msg);
        if (reason != null) body.addProperty("reason", reason);
        writeJson(ex, status, body);
    }
}
