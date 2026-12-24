package com.hungerbridge.common.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.security.RequestSigning;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Base class for authenticated JSON endpoints. Enforces, in order:
 * per-address rate limit → exact path → HTTP method → credentials present → body size/JSON
 * shape → HMAC auth with the per-token rate limit → permission node →
 * {@link #handleAuthorized}. Any uncaught exception becomes a JSON
 * 500 instead of a dropped connection.
 */
public abstract class ApiHandler implements HttpHandler {

    protected final Config config;
    protected final Logger logger;
    private final String path;
    private final String method;
    private final String permission;
    /** The {@code Allow} header of a 405. */
    private String allowed;

    /**
     * @param permission permission node required, or {@code null} for "any valid token"
     */
    protected ApiHandler(Config config, Logger logger, String path, String method, String permission) {
        this.config = config;
        this.logger = logger;
        this.path = path;
        this.method = method;
        this.permission = permission;
        this.allowed = method;
    }

    public final String path() {
        return path;
    }

    public final String method() {
        return method;
    }

    /** {@code null} for "any valid token". */
    public final String permission() {
        return permission;
    }

    /** One route for the handlers of a path that has several methods. */
    public static HttpHandler route(List<ApiHandler> handlers) {
        if (handlers.size() == 1) return handlers.get(0);
        String allowed = String.join(", ", handlers.stream().map(ApiHandler::method).toList());
        handlers.forEach(h -> h.allowed = allowed);
        return ex -> handlers.stream().filter(h -> h.method.equalsIgnoreCase(ex.getRequestMethod())).findFirst()
                .orElse(handlers.get(0)).handle(ex);
    }

    @Override
    public final void handle(HttpExchange ex) throws IOException {
        try {
            if (!HttpUtil.allowAddress(ex, config)) return;
            if (!HttpUtil.requestPath(ex).equals(path)) {
                HttpUtil.unknownEndpoint(ex, config);
                return;
            }
            if (!method.equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", allowed);
                HttpUtil.error(ex, 405, "method_not_allowed", "Use " + allowed, config);
                return;
            }
            if (!HttpUtil.hasCredentials(ex)) {
                HttpUtil.writeAuthFailure(ex, HttpUtil.AuthResult.fail(401, "unauthorized", "missing_credentials"));
                return;
            }
            JsonObject body = null;
            if (!"GET".equals(method)) {
                try {
                    body = HttpUtil.readJson(ex);
                } catch (HttpUtil.PayloadTooLargeException e) {
                    HttpUtil.error(ex, 413, "request_too_large", e.getMessage(), config);
                    return;
                }
            }
            HttpUtil.AuthResult auth = HttpUtil.authenticate(ex, config, path, body);
            if (!auth.ok) {
                HttpUtil.writeAuthFailure(ex, auth);
                return;
            }
            if (permission != null && !HttpUtil.checkAcl(ex, config, permission)) {
                HttpUtil.error(ex, 403, "forbidden", "Token lacks permission '" + permission + "'", config);
                return;
            }
            handleAuthorized(ex, body == null ? new JsonObject() : body);
        } catch (HttpUtil.BadRequestException e) {
            HttpUtil.error(ex, 400, "bad_request", e.getMessage(), config);
        } catch (Exception e) {
            if (logger != null) logger.error("Unhandled error in " + path + ": " + e);
            if (!HttpUtil.hasResponded(ex)) {
                HttpUtil.error(ex, 500, "internal_error", "Internal server error", config);
            } else {
                ex.close();
            }
        }
    }

    protected abstract void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException;

    // --- strict field accessors (wrong type → 400) -----------------------------------------

    protected static String requireString(JsonObject body, String field) throws HttpUtil.BadRequestException {
        String value = optString(body, field, null);
        if (value == null || value.isBlank()) {
            throw new HttpUtil.BadRequestException("Missing field: " + field);
        }
        return value;
    }

    protected static String optString(JsonObject body, String field, String fallback) throws HttpUtil.BadRequestException {
        if (body == null || !body.has(field)) return fallback;
        JsonElement el = body.get(field);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new HttpUtil.BadRequestException("Field '" + field + "' must be a string");
        }
        return el.getAsString();
    }

    /** A whole number; {@code fallback} if the field is missing. */
    protected static long optLong(JsonObject body, String field, long fallback) throws HttpUtil.BadRequestException {
        if (body == null || !body.has(field)) return fallback;
        JsonElement el = body.get(field);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            try {
                return el.getAsBigDecimal().longValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                // not a whole number, or too large
            }
        }
        throw new HttpUtil.BadRequestException("Field '" + field + "' must be a whole number");
    }

    /** The value of a query parameter; {@code null} if it is missing. Repeated ones: the last in canonical order. */
    protected static String queryParameter(HttpExchange ex, String name) {
        // The canonical query is the form the signature covers: the raw one can be rewritten
        // without breaking the signature (%68istory=5, or the order of repeated keys).
        String value = null;
        for (String param : RequestSigning.canonicalQuery(ex.getRequestURI().getRawQuery()).split("&")) {
            int eq = param.indexOf('=');
            if (eq > 0 && param.substring(0, eq).equals(name)) value = URLDecoder.decode(param.substring(eq + 1), StandardCharsets.UTF_8);
        }
        return value;
    }

    protected static boolean optBoolean(JsonObject body, String field, boolean fallback) throws HttpUtil.BadRequestException {
        if (body == null || !body.has(field)) return fallback;
        JsonElement el = body.get(field);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new HttpUtil.BadRequestException("Field '" + field + "' must be a boolean");
        }
        return el.getAsBoolean();
    }
}
