package com.hungerbridge.common;

import com.hungerbridge.common.message.BridgeMessage;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.security.TokenUsage;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code /hungerbridge} ({@code /hb}) for every loader: platforms only parse arguments and
 * render the returned {@link BridgeMessage}s. Console only (pickups print a secret).
 */
public final class CommonCommandHandler {

    /** Lifetime of the pickup printed by {@code token create} and {@code token rotate}. */
    public static final int PICKUP_TTL_SECONDS = 300;

    static final List<String> USAGE = List.of(
            "/hb help",
            "/hb reload",
            "/hb token list",
            "/hb token create <id> <policy> [expirySeconds]",
            "/hb token rotate <id> [overlapSeconds]",
            "/hb token revoke <id>",
            "/hb token remove <id>");

    private CommonCommandHandler() {}

    public static List<BridgeMessage> handle(BridgeServer bridge, String[] args) {
        List<BridgeMessage> out = new ArrayList<>();
        try {
            String sub = args == null || args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
            switch (sub) {
                case "help" -> help(out);
                case "reload" -> reload(bridge, out);
                case "token" -> token(bridge, args, out);
                default -> {
                    out.add(BridgeMessage.header("Commands"));
                    out.add(BridgeMessage.error("Unknown command: " + args[0]));
                    USAGE.forEach(u -> out.add(BridgeMessage.usage(u)));
                }
            }
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            out.add(BridgeMessage.error("Command failed: " + message));
            if (bridge != null && bridge.getLogger() != null) bridge.getLogger().error("/hb command failed: " + e);
        }
        return out;
    }

    private static void help(List<BridgeMessage> out) {
        out.add(BridgeMessage.header("Commands"));
        USAGE.forEach(u -> out.add(BridgeMessage.usage(u)));
        out.add(BridgeMessage.info("/hb is short for /hungerbridge; console only"));
    }

    private static void reload(BridgeServer bridge, List<BridgeMessage> out) {
        out.add(BridgeMessage.header("Reload"));
        if (bridge == null) {
            out.add(BridgeMessage.error("The bridge is not running"));
        } else if (bridge.reloadConfig()) {
            out.add(BridgeMessage.success("Configuration reloaded from disk"));
        } else {
            out.add(BridgeMessage.error("Nothing was reloaded; the server log says which file is invalid"));
        }
    }

    private static void token(BridgeServer bridge, String[] args, List<BridgeMessage> out) {
        String sub = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        TokenManager tm = bridge != null && bridge.getConfig() != null ? bridge.getConfig().getTokenManager() : null;
        switch (sub) {
            case "list" -> {
                if (!available(tm, "Tokens", out)) return;
                Map<String, TokenManager.Token> tokens = tm.listTokens();
                out.add(BridgeMessage.header("Tokens (" + tokens.size() + ")"));
                if (tokens.isEmpty()) out.add(BridgeMessage.info("No tokens. Create one with /hb token create <id> <policy>"));
                for (TokenManager.Token t : tokens.values()) {
                    out.add(BridgeMessage.detail(t.id, "policy " + t.policyId + " · " + (t.revoked ? "revoked" : t.isExpired() ? "expired" : t.uncollected ? "waiting for its pickup" : "active")
                            + used(tm.usage(t.id))
                            + " · expires " + (t.expiry > 0 ? Instant.ofEpochSecond(t.expiry).toString() : "never")
                            + (t.mintedBy == null ? "" : " · created by " + t.mintedBy + (t.name == null ? "" : " as \"" + t.name + "\""))));
                }
            }
            case "create" -> {
                if (args.length < 4) {
                    missing("Token not created", "<id> and <policy>", USAGE.get(3), out);
                    return;
                }
                if (!available(tm, "Token created", out)) return;
                create(bridge, tm, args, out);
            }
            case "rotate", "revoke", "remove" -> {
                String title = "Token " + sub + "d";
                if (args.length < 3) {
                    missing("Token " + sub, "<id>", "/hb token " + sub + " <id>", out);
                    return;
                }
                if (!available(tm, title, out)) return;
                change(tm, sub, title, args[2], args.length > 3 ? args[3] : null, out);
            }
            default -> {
                out.add(BridgeMessage.header("Tokens"));
                if (!sub.isEmpty()) out.add(BridgeMessage.error("Unknown token command: " + args[1]));
                USAGE.subList(2, USAGE.size()).forEach(u -> out.add(BridgeMessage.usage(u)));
            }
        }
    }

    private static String used(TokenUsage.Entry usage) {
        return usage.lastUsed() == 0L ? "" : " · last used " + Instant.ofEpochSecond(usage.lastUsed()) + " · " + usage.requests() + " requests";
    }

    private static void create(BridgeServer bridge, TokenManager tm, String[] args, List<BridgeMessage> out) {
        String id = args[2];
        String policyId = args[3];
        TokensConfig policies = bridge.getConfig().getTokensConfig();
        out.add(BridgeMessage.header("Token created"));
        if (policies != null && !policies.hasPolicy(policyId)) {
            out.set(0, BridgeMessage.header("Token not created"));
            out.add(BridgeMessage.error("Unknown policy: " + policyId));
            out.add(BridgeMessage.info("Policies: " + String.join(", ", policies.policies.keySet())));
            return;
        }
        long expirySeconds = 0L;
        if (args.length >= 5) {
            try {
                expirySeconds = Long.parseLong(args[4]);
                if (expirySeconds < 0 || expirySeconds > TokenManager.MAX_EXPIRY_SECONDS) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                out.set(0, BridgeMessage.header("Token not created"));
                out.add(BridgeMessage.error("expirySeconds must be a whole number of seconds, got " + args[4]));
                return;
            }
        } else if (policies != null) {
            expirySeconds = policies.getPolicy(policyId).defaultExpiry;
            if (expirySeconds == TokensConfig.TokenPolicy.INVALID_EXPIRY) {
                out.set(0, BridgeMessage.header("Token not created"));
                out.add(BridgeMessage.error("default-expiry of policy " + policyId + " in policies.yaml is not a number of seconds"));
                out.add(BridgeMessage.info("Fix it, or give the expiry in seconds (0 = never) after the policy"));
                return;
            }
        }
        TokenManager.IssueResult issued = tm.issueForPolicy(id, policyId, expirySeconds, PICKUP_TTL_SECONDS);
        if (issued == null) {
            out.set(0, BridgeMessage.header("Token not created"));
            out.add(BridgeMessage.error("A token with id " + id + " already exists"));
            out.add(BridgeMessage.info("For a new secret: /hb token rotate " + id + ". To use the id for another token: /hb token remove " + id));
            return;
        }
        out.add(BridgeMessage.success(issued.tokenId + " uses policy " + policyId));
        TokenManager.Token token = tm.listTokens().get(issued.tokenId);
        if (token != null && token.expiry > 0) out.add(BridgeMessage.detail("Expires", Instant.ofEpochSecond(token.expiry).toString()));
        pickup(issued, out);
        out.add(BridgeMessage.info("If nobody uses it by then, the token is removed"));
    }

    private static void change(TokenManager tm, String action, String title, String id, String overlapSeconds, List<BridgeMessage> out) {
        out.add(BridgeMessage.header(title));
        int minted = tm.mintedFrom(id).size();
        switch (action) {
            case "rotate" -> {
                long overlap = 0L;
                try {
                    if (overlapSeconds != null) overlap = Long.parseLong(overlapSeconds);
                    if (overlap < 0L || overlap > TokenManager.MAX_OVERLAP_SECONDS) throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    out.add(BridgeMessage.error("overlapSeconds must be a whole number of seconds up to " + TokenManager.MAX_OVERLAP_SECONDS + ", got " + overlapSeconds));
                    return;
                }
                TokenManager.IssueResult rotated = tm.rotateTokenWithPickup(id, PICKUP_TTL_SECONDS, overlap);
                if (rotated == null) {
                    out.add(BridgeMessage.error("No active token with id " + id));
                    return;
                }
                if (overlap > 0L) {
                    out.add(BridgeMessage.success(id + " has a new secret; the old secret works for another " + overlap + " seconds"));
                } else {
                    out.add(BridgeMessage.success(id + " has a new secret; the old secret no longer works"));
                    minted(minted, "revoked", out);
                }
                pickup(rotated, out);
            }
            case "revoke" -> {
                if (tm.revokeToken(id)) {
                    out.add(BridgeMessage.success(id + " can no longer authenticate"));
                    minted(minted, "revoked", out);
                } else out.add(BridgeMessage.error("No token with id " + id));
            }
            default -> {
                if (tm.removeToken(id)) {
                    out.add(BridgeMessage.success(id + " was deleted"));
                    minted(minted, "deleted", out);
                } else out.add(BridgeMessage.error("No token with id " + id));
            }
        }
    }

    private static void minted(int count, String what, List<BridgeMessage> out) {
        if (count > 0) out.add(BridgeMessage.warning("Also " + what + ": " + count + (count == 1 ? " token" : " tokens") + " created with it through the API"));
    }

    private static void pickup(TokenManager.IssueResult issued, List<BridgeMessage> out) {
        out.add(BridgeMessage.detail("Pickup URL", "/pickup/" + issued.pickupId + "?passkey=" + issued.passkey));
        out.add(BridgeMessage.warning("The pickup URL works once and expires in " + PICKUP_TTL_SECONDS / 60 + " minutes"));
    }

    private static boolean available(TokenManager tm, String title, List<BridgeMessage> out) {
        if (tm != null) return true;
        out.add(BridgeMessage.header(title));
        out.add(BridgeMessage.error("The token manager is not available"));
        return false;
    }

    private static void missing(String title, String what, String usage, List<BridgeMessage> out) {
        out.add(BridgeMessage.header(title));
        out.add(BridgeMessage.error("Missing " + what));
        out.add(BridgeMessage.usage(usage));
    }
}
