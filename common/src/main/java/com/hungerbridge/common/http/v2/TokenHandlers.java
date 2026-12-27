package com.hungerbridge.common.http.v2;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.RequestSigning;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.security.TokenManager.TokenException;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * {@code /auth/tokens}: a token creates others, lists them, gives them a new secret and ends them.
 *
 * <p>A new token can never do more than the one that creates it, see {@link TokenManager#mint}, and a
 * token can only manage itself and those that go back to it. For any other id the answer is the same as
 * for one that doesn't exist. A secret is in no file and no log: the response is its only copy.
 */
public final class TokenHandlers {

    /** Shown on the console, so nothing that could look like something else there. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]([A-Za-z0-9_. -]{0,62}[A-Za-z0-9_.-])?");

    private TokenHandlers() {}

    public static List<ApiHandler> all(Config config, Logger logger) {
        return List.of(new Create(config, logger), new ListAll(config, logger), new Rotate(config, logger),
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
                }
            }
        }

        abstract void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException;

        final List<String> permissionsOf(HttpExchange ex, TokenManager.Token token) {
            return HttpUtil.mergedPermissions(token, RequestState.of(ex).rules(config));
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

        final void log(String message) {
            if (logger != null) logger.info(message + " through the API");
        }
    }

    /** {@code POST /auth/tokens} — {@code {"permissions": ["players.list"], "expiry_seconds": 3600, "name": "dashboard"}}. */
    private static final class Create extends TokenHandler {
        Create(Config config, Logger logger) {
            super(config, logger, "/auth/tokens", "POST", Permissions.TOKENS_CREATE, Set.of("permissions", "expiry_seconds", "name"));
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException {
            List<String> permissions = permissions(body);
            Long expirySeconds = body.has("expiry_seconds") ? optLong(body, "expiry_seconds", 0L) : null;
            if (expirySeconds != null && (expirySeconds < 0L || expirySeconds > TokenManager.MAX_EXPIRY_SECONDS)) {
                throw new HttpUtil.BadRequestException("Field 'expiry_seconds' must be from 0 (never) to " + TokenManager.MAX_EXPIRY_SECONDS);
            }
            String name = optString(body, "name", null);
            if (name != null && !NAME.matcher(name).matches()) {
                throw new HttpUtil.BadRequestException("Field 'name' must be 1 to 64 letters, digits, '_', '.', '-' and spaces, without a space at either end");
            }

            // The server chooses the id, so that nobody can take one that looks like somebody else's.
            TokenManager.Token token = tm.mint(caller.id, HttpUtil.authSalt(ex), permissionsOf(ex, caller), permissions, name, expirySeconds);
            RequestState.of(ex).note("created", token.id);
            log("Token " + caller.id + " created token " + token.id + (name == null ? "" : " \"" + name + "\"") + " with " + String.join(", ", token.permissions)
                    + ", expires " + (token.expiry > 0L ? Instant.ofEpochSecond(token.expiry) : "never") + ",");
            try {
                HttpUtil.writeJson(ex, 200, withSecret(ex, tm, token));
            } catch (IOException e) {
                tm.removeToken(token.id); // nobody got its secret
                throw e;
            }
        }

        private static List<String> permissions(JsonObject body) throws HttpUtil.BadRequestException {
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

    /** {@code GET /auth/tokens} — the tokens that go back to the caller. */
    private static final class ListAll extends TokenHandler {
        ListAll(Config config, Logger logger) {
            super(config, logger, "/auth/tokens", "GET", Permissions.TOKENS_LIST, Set.of());
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException {
            JsonArray tokens = new JsonArray();
            for (TokenManager.Token t : tm.allMintedFrom(caller.id)) {
                tokens.add(Json.obj("token_id", t.id, "name", t.name, "created_by", t.mintedBy, "created_at", t.createdAt, "expiry", t.expiry,
                        "status", t.revoked ? "revoked" : t.isExpired() ? "expired" : "active", "permissions", permissionsOf(ex, t)));
            }
            JsonObject resp = Json.obj("ok", true);
            resp.add("tokens", tokens);
            HttpUtil.writeJson(ex, 200, resp);
        }
    }

    /** {@code POST /auth/tokens/rotate} — {@code {"token_id": "..."}}. */
    private static final class Rotate extends TokenHandler {
        Rotate(Config config, Logger logger) {
            super(config, logger, "/auth/tokens/rotate", "POST", Permissions.TOKENS_ROTATE, Set.of("token_id"));
        }

        @Override
        void handle(HttpExchange ex, JsonObject body, TokenManager tm, TokenManager.Token caller) throws IOException, TokenException {
            TokenManager.Change change = tm.rotateAs(caller.id, HttpUtil.authSalt(ex), target(ex, body));
            log("Token " + caller.id + " gave token " + change.token().id + " a new secret");
            JsonObject resp = withSecret(ex, tm, change.token());
            resp.addProperty("also_ended", change.alsoEnded());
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

    private static String shorten(String text, int max) {
        return text.length() > max ? text.substring(0, max) + "..." : text;
    }
}
