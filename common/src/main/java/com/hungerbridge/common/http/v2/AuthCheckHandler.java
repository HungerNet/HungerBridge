package com.hungerbridge.common.http.v2;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.TokensConfig;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.security.RateLimits;
import com.hungerbridge.common.security.TokenManager;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;

/**
 * GET /auth/check — identity and <i>effective</i> permissions of the calling token
 * (token + policy permissions), and the limits of its policy. Available to every valid token;
 * failures are regular 401 responses with a {@code reason}.
 */
public final class AuthCheckHandler extends ApiHandler {

    public AuthCheckHandler(Config config, Logger logger) {
        super(config, logger, "/auth/check", "GET", null);
    }

    @Override
    protected void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
        TokenManager.Token t = HttpUtil.authToken(ex);
        Config.Rules rules = RequestState.of(ex).rules(config);
        JsonArray perms = new JsonArray();
        for (String p : HttpUtil.mergedPermissions(t, rules)) perms.add(p);
        JsonObject resp = Json.obj("ok", true, "token_id", t.id, "policy_id", t.policyId, "permissions", perms);
        resp.addProperty("expiry", t.expiry);
        TokensConfig.TokenPolicy policy = HttpUtil.policy(t, rules);
        RateLimits.Bucket limit = HttpUtil.tokenRateLimit(policy, rules);
        resp.add("allowed_ips", Json.GSON.toJsonTree(policy == null ? null : policy.allowedIps));
        resp.add("rate_limit", Json.obj("burst", limit.burst(), "rps", limit.rps()));
        resp.add("allowed_commands", Json.GSON.toJsonTree(policy == null || policy.allowedCommands == null ? null : policy.allowedCommands.names()));
        HttpUtil.writeJson(ex, 200, resp);
    }
}
