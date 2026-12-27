package com.hungerbridge.common.http.v2;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.TokensConfig;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.RateLimits;
import com.hungerbridge.common.security.RequestSigning;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.security.TokenManager.TokenException;
import com.hungerbridge.common.security.TokenUsage;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * {@code /auth/tokens}: a token creates others, lists and changes them, gives them a new secret and ends them.
 *
 * <p>A new token can never do more than the one that creates it, see {@link TokenManager#mint}, and a
 * token can only manage itself and those that go back to it. For any other id the answer is the same as
 * for one that doesn't exist. A secret is in no file and no log: the response is its only copy.
 */
public final class TokenHandlers {

    /** Shown on the console, so nothing that could look like something else there. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]([A-Za-z0-9_. -]{0,62}[A-Za-z0-9_.-])?");

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private TokenHandlers() {}

    public static List<ApiHandler> all(Config config, Logger logger) {
        return List.of(new Create(config, logger), new Update(config, logger), new ListAll(config, logger), new Rotate(config, logger),
                new End(config, logger, "/auth/tokens/revoke", true), new End(config, logger, "/auth/tokens/remove", false));
    }

    private abstract static class TokenHandler extends ApiHandler {
        private final Set<String> fields;

        TokenHandler(Config config, Logger logger, String path, String method, String permission, Set<String> fields) {
            super(config, logger, path, method, permission);
            this.fields = fields;
        }

        @Override
        protected final void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
            // Ignored, a mistyped limit would leave a token with more than was meant.
            for (String field : body.keySet()) {
                if (!fields.contains(field)) {
                    throw new HttpUtil.BadRequestException("Unknown field: " + shorten(field, 64) + ". Known are " + String.join(", ", new TreeSet<>(fields)));
                }
            }
            try {
                handle(ex, body, config.getTokenManager(), HttpUtil.authToken(ex));
            } catch (TokenException e) {
                switch (e.reason) {
                    case CALLER_NOT_USABLE -> HttpUtil.error(ex, 401, "unauthorized", "Authentication required", config, "invalid_credentials");
                    case NOT_FOUND -> HttpUtil.error(ex, 404, "not_found", e.getMessage(), config, "token_not_found");
                    case NOT_ACTIVE -> HttpUtil.error(ex, 403, "forbidden", e.getMessage(), config, "token_not_active");
                    case PERMISSION_NOT_HELD -> HttpUtil.error(ex, 403, "forbidden", e.getMessage(), config, "permission_not_held");
                    case EXPIRY_TOO_LATE -> HttpUtil.error(ex, 403, "forbidden", e.getMessage(), config, "expiry_too_late");
                    case TOO_MANY -> HttpUtil.error(ex, 403, "forbidden", e.getMessage(), config, "too_many_tokens");
                    case RATE_LIMIT_TOO_HIGH -> HttpUtil.error(ex, 403, "forbidden", e.getMessage(), config, "rate_limit_too_high");
                    case REQUEST_ID_USED -> HttpUtil.error(ex, 403, "forbidden", e.getMessage(), config, "request_id_used");
                }
            }
        }

        abstract void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException;

        final List<String> permissionsOf(HttpExchange ex, TokenManager.Token token) {
            return HttpUtil.mergedPermissions(token, RequestState.of(ex).rules(config));
        }

        final JsonObject describe(HttpExchange ex, TokenManager tm, TokenManager.Token t) {
            return Json.obj("token_id", t.id, "name", t.name, "created_by", t.mintedBy, "created_at", t.createdAt, "expiry", t.expiry,
                    "status", t.revoked ? "revoked" : t.isExpired() ? "expired" : "active", "permissions", permissionsOf(ex, t),
                    "rate_limit", limit(HttpUtil.rateLimit(t, RequestState.of(ex).rules(config))), "usage", usage(tm, t));
        }

        /** The field {@code token_id}, which is always required: nobody should end their own token by leaving it out. */
        final String target(HttpExchange ex, JsonObject body) throws IOException {
            String id = requireString(body, "token_id");
            // The audit log redacts every parameter with "token" in its name.
            RequestState.of(ex).note("target", shorten(id, TokenManager.MAX_ID_LENGTH));
            return id;
        }

        final JsonObject withSecret(HttpExchange ex, TokenManager tm, TokenManager.Token token) {
            return Json.obj("ok", true, "token_id", token.id,
                    "token_secret", RequestSigning.bytesToHex(tm.deriveTokenKey(token.id, token.salt)),
                    "permissions", permissionsOf(ex, token), "expiry", token.expiry);
        }

        static Long expirySeconds(JsonObject body) throws HttpUtil.BadRequestException {
            Long seconds = body.has("expiry_seconds") ? optLong(body, "expiry_seconds", 0L) : null;
            if (seconds != null && (seconds < 0L || seconds > TokenManager.MAX_EXPIRY_SECONDS)) {
                throw new HttpUtil.BadRequestException("Field 'expiry_seconds' must be from 0 (never) to " + TokenManager.MAX_EXPIRY_SECONDS);
            }
            return seconds;
        }

        static String name(JsonObject body) throws HttpUtil.BadRequestException {
            String name = optString(body, "name", null);
            if (name != null && !NAME.matcher(name).matches()) {
                throw new HttpUtil.BadRequestException("Field 'name' must be 1 to 64 letters, digits, '_', '.', '-' and spaces, without a space at either end");
            }
            return name;
        }

        /** The field {@code rate_limit}; {@code null} if it is missing. */
        final RateLimits.Bucket rateLimit(HttpExchange ex, JsonObject body, TokenManager.Token caller) throws HttpUtil.BadRequestException, TokenException {
            if (!body.has("rate_limit")) return null;
            if (!(body.get("rate_limit") instanceof JsonObject limit) || !limit.keySet().equals(Set.of("burst", "rps"))) {
                throw new HttpUtil.BadRequestException("Field 'rate_limit' must have 'burst' and 'rps' and nothing else");
            }
            long burst = optLong(limit, "burst", 0L);
            long rps = optLong(limit, "rps", 0L);
            if (burst < 1L || rps < 1L || burst > Integer.MAX_VALUE || rps > Integer.MAX_VALUE) throw new HttpUtil.BadRequestException("'burst' and 'rps' must be at least 1");
            RateLimits.Bucket asked = new RateLimits.Bucket((int) burst, (int) rps);
            Config.Rules rules = RequestState.of(ex).rules(config);
            TokensConfig.TokenPolicy policy = HttpUtil.policy(caller, rules);
            if (policy == null || policy.createdRateLimit == null) {
                throw new TokenException(TokenException.Reason.RATE_LIMIT_TOO_HIGH, "Tokens created with this one share its rate limit. created-tokens.rate-limit of its policy would let them have their own");
            }
            RateLimits.Bucket max = HttpUtil.hasOwnLimit(caller, rules) ? HttpUtil.rateLimit(caller, rules) : policy.createdRateLimit;
            if (!asked.isWithin(max)) {
                throw new TokenException(TokenException.Reason.RATE_LIMIT_TOO_HIGH, "The token can give a rate limit of at most burst " + max.burst() + " and rps " + max.rps());
            }
            return asked;
        }

        final void log(String message) {
            if (logger != null) logger.info(message + " through the API");
        }
    }

    /** {@code POST /auth/tokens} — {@code {"permissions": ["players.list"], "expiry_seconds": 3600, "name": "dashboard"}}. */
    private static final class Create extends TokenHandler {
        Create(Config config, Logger logger) {
            super(config, logger, "/auth/tokens", "POST", Permissions.TOKENS_CREATE, Set.of("permissions", "expiry_seconds", "name", "rate_limit", "request_id"));
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException {
            List<String> permissions = permissions(body);
            String name = name(body);
            String requestId = optString(body, "request_id", null);
            if (requestId != null && !REQUEST_ID.matcher(requestId).matches()) {
                throw new HttpUtil.BadRequestException("Field 'request_id' must be 8 to 64 letters, digits, '_' and '-'");
            }
            Config.Rules rules = RequestState.of(ex).rules(config);
            RateLimits.Bucket limit = rateLimit(ex, body, caller);
            if (limit == null && HttpUtil.hasOwnLimit(caller, rules)) limit = HttpUtil.rateLimit(caller, rules); // never more than its creator
            TokensConfig.TokenPolicy policy = HttpUtil.policy(caller, rules);

            // The server chooses the id, so that nobody can take one that looks like somebody else's.
            TokenManager.Minted minted = tm.mint(caller.id, HttpUtil.authSalt(ex), permissionsOf(ex, caller),
                    new TokenManager.Wish(permissions, name, expirySeconds(body), limit, requestId), policy == null ? TokenManager.MAX_MINTED : policy.maxCreated);
            TokenManager.Token token = minted.token();
            RequestState.of(ex).note("created", token.id);
            if (minted.created()) log("Token " + caller.id + " created token " + token.id + (name == null ? "" : " \"" + name + "\"") + " with " + String.join(", ", token.permissions)
                    + ", expires " + (token.expiry > 0L ? Instant.ofEpochSecond(token.expiry) : "never") + ",");
            try {
                HttpUtil.writeJson(ex, 200, withSecret(ex, tm, token));
            } catch (IOException e) {
                if (minted.created()) tm.removeToken(token.id); // nobody got its secret
                throw e;
            }
        }

        static List<String> permissions(JsonObject body) throws HttpUtil.BadRequestException {
            JsonElement list = body.get("permissions");
            if (list == null) throw new HttpUtil.BadRequestException("Missing field: permissions");
            List<String> nodes = new ArrayList<>();
            if (list.isJsonArray()) {
                for (JsonElement node : list.getAsJsonArray()) {
                    if (!node.isJsonPrimitive() || !node.getAsJsonPrimitive().isString()) {
                        throw new HttpUtil.BadRequestException("Field 'permissions' must be a list of strings");
                    }
                    String name = node.getAsString();
                    if (!name.equals(name.trim()) || !Permissions.isMeaningful(name)) {
                        throw new HttpUtil.BadRequestException("Unknown permission: " + shorten(name, 64));
                    }
                    nodes.add(name);
                }
            }
            if (nodes.isEmpty()) throw new HttpUtil.BadRequestException("Field 'permissions' must be a list with at least one permission");
            return Permissions.normalize(nodes);
        }
    }

    /** {@code POST /auth/tokens/update} — {@code {"token_id": "...", "permissions": ["players.list"]}}: only the fields that are there change. */
    private static final class Update extends TokenHandler {
        Update(Config config, Logger logger) {
            super(config, logger, "/auth/tokens/update", "POST", Permissions.TOKENS_CREATE, Set.of("token_id", "permissions", "expiry_seconds", "name", "rate_limit"));
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException {
            String id = target(ex, body);
            if (body.size() < 2) throw new HttpUtil.BadRequestException("Nothing to change: give permissions, expiry_seconds, name or rate_limit");
            TokenManager.Token token = tm.updateAs(caller.id, HttpUtil.authSalt(ex), permissionsOf(ex, caller), id, new TokenManager.Wish(
                    body.has("permissions") ? Create.permissions(body) : null, name(body), expirySeconds(body), rateLimit(ex, body, caller), null));
            log("Token " + caller.id + " changed token " + token.id + ", which has " + String.join(", ", token.permissions) + " now and expires "
                    + (token.expiry > 0L ? Instant.ofEpochSecond(token.expiry) : "never") + ",");
            JsonObject resp = Json.obj("ok", true);
            resp.add("token", describe(ex, tm, token));
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** {@code GET /auth/tokens} — the tokens that go back to the caller. */
    private static final class ListAll extends TokenHandler {
        ListAll(Config config, Logger logger) {
            super(config, logger, "/auth/tokens", "GET", Permissions.TOKENS_LIST, Set.of());
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException {
            JsonArray tokens = new JsonArray();
            for (TokenManager.Token t : tm.allMintedFrom(caller.id)) {
                tokens.add(describe(ex, tm, t));
            }
            JsonObject resp = Json.obj("ok", true);
            resp.add("tokens", tokens);
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** {@code POST /auth/tokens/rotate} — {@code {"token_id": "...", "overlap_seconds": 600}}. */
    private static final class Rotate extends TokenHandler {
        Rotate(Config config, Logger logger) {
            super(config, logger, "/auth/tokens/rotate", "POST", Permissions.TOKENS_ROTATE, Set.of("token_id", "overlap_seconds"));
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException {
            String id = target(ex, body);
            long overlap = optLong(body, "overlap_seconds", 0L);
            if (overlap < 0L || overlap > TokenManager.MAX_OVERLAP_SECONDS) {
                throw new HttpUtil.BadRequestException("Field 'overlap_seconds' must be from 0 to " + TokenManager.MAX_OVERLAP_SECONDS);
            }
            TokenManager.Change change = tm.rotateAs(caller.id, HttpUtil.authSalt(ex), id, overlap);
            log("Token " + caller.id + " gave token " + change.token().id + " a new secret" + (overlap > 0L ? "; the one before works for another " + overlap + " seconds" : ""));
            JsonObject resp = withSecret(ex, tm, change.token());
            resp.addProperty("also_ended", change.alsoEnded());
            resp.addProperty("previous_secret_until", change.token().hasPrevious() ? change.token().previousUntil : 0L);
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** {@code POST /auth/tokens/revoke} and {@code /auth/tokens/remove} — {@code {"token_id": "..."}}. */
    private static final class End extends TokenHandler {
        private final boolean revoke;

        End(Config config, Logger logger, String path, boolean revoke) {
            super(config, logger, path, "POST", Permissions.TOKENS_REVOKE, Set.of("token_id"));
            this.revoke = revoke;
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException {
            String id = target(ex, body);
            String salt = HttpUtil.authSalt(ex);
            TokenManager.Change change = revoke ? tm.revokeAs(caller.id, salt, id) : tm.removeAs(caller.id, salt, id);
            if (change.changed()) log("Token " + caller.id + (revoke ? " revoked" : " removed") + " token " + change.token().id);
            HttpUtil.writeJson(ex, 200, Json.obj("ok", true, "changed", change.changed(), "token_id", change.token().id, "also_ended", change.alsoEnded()));
        }
    }

    static JsonObject limit(RateLimits.Bucket limit) {
        return Json.obj("burst", limit.burst(), "rps", limit.rps());
    }

    static JsonObject usage(TokenManager tm, TokenManager.Token token) {
        TokenUsage.Entry usage = tm.usage(token.id);
        return Json.obj("last_used", usage.lastUsed(), "requests", usage.requests(), "limited", usage.limited());
    }

    private static String shorten(String text, int max) {
        return text.length() > max ? text.substring(0, max) + "..." : text;
    }
}
