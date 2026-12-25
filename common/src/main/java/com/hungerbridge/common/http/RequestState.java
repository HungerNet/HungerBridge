package com.hungerbridge.common.http;

import com.google.gson.JsonObject;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.security.TokenManager;
import com.sun.net.httpserver.HttpExchange;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-request state (authenticated token, parsed body, "response sent" flag).
 *
 * <p><b>Why not {@code HttpExchange#setAttribute}:</b> in the JDK implementation
 * ({@code sun.net.httpserver.ExchangeImpl}, verified on JDK 21 and 25) exchange
 * attributes are backed by the <i>HttpContext's</i> attribute map, i.e. shared by every
 * concurrent request to the same endpoint. Storing the authenticated token there let one
 * request's ACL check see another request's token.
 *
 * <p>A request is handled start-to-finish (filters + handler) on one worker thread, so the
 * state is thread-confined; {@code BridgeServer}'s outermost filter binds and clears it.
 */
public final class RequestState {

    private static final ThreadLocal<RequestState> CURRENT = new ThreadLocal<>();

    private final HttpExchange exchange;
    private Config.Rules rules;
    boolean responded;
    String remoteIp;
    JsonObject json;
    String tokenId;
    TokenManager.Token token;
    /** The salt of the token's secret that signed the request. */
    String salt;
    private String refusedToken;
    private String refusal;
    private final Map<String, String> outcome = new LinkedHashMap<>();

    private RequestState(HttpExchange exchange) {
        this.exchange = exchange;
    }

    /** State for {@code ex}; created (and bound to this thread) on first use. */
    public static RequestState of(HttpExchange ex) {
        RequestState s = CURRENT.get();
        if (s == null || s.exchange != ex) {
            s = new RequestState(ex);
            CURRENT.set(s);
        }
        return s;
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** The rules that judge this request, also if the configuration is reloaded meanwhile. */
    public Config.Rules rules(Config config) {
        if (rules == null) rules = config.rules();
        return rules;
    }

    /** From now on the current rules count. Returns whether they are others than before. */
    boolean renewRules(Config config) {
        Config.Rules before = rules(config);
        rules = config.rules();
        return rules != before;
    }

    /** Set once per request by {@code BridgeServer}'s outermost filter. */
    public void setRemoteIp(String ip) {
        remoteIp = ip;
    }

    /** The passkey of a pickup proves what a signature would: the audit log names the token. */
    public void setPickedUp(String pickedUpTokenId) {
        tokenId = pickedUpTokenId;
    }

    /** The signature is right, so the audit log can name the token, but the request is refused. */
    void refuse(String signedBy, String reason) {
        refusedToken = signedBy;
        refusal = reason;
    }

    /** What came of the request, for the audit log: only a handler knows who {@code "player": "steve"} is. */
    public void note(String name, String value) {
        outcome.put(name, value);
    }

    public Map<String, String> outcome() {
        return Collections.unmodifiableMap(outcome);
    }

    /** The token that signed a refused request; {@code null} if nothing proves who sent it. */
    public String refusedToken() {
        return refusedToken;
    }

    public String refusal() {
        return refusal;
    }

    public JsonObject json() {
        return json;
    }

    public String tokenId() {
        return tokenId;
    }

    public TokenManager.Token token() {
        return token;
    }
}
