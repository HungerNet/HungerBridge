package com.hungerbridge.common;

import com.hungerbridge.common.security.AllowedCommands;
import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.RateLimits;
import com.hungerbridge.common.security.TokenManager;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The policies of {@code policies.yaml}. Only what the file says exists: there are no built-in
 * policies, so a token whose policy is missing has no permissions.
 */
public final class TokensConfig {
    private static final Set<String> KEYS =
            Set.of("id", "default-expiry", "permissions", "allowed-ips", "rate-limit", "allowed-commands", "created-tokens");
    private static final Set<String> CREATED_TOKENS_KEYS = Set.of("max", "rate-limit", "allowed-ips");
    /** The highest {@code created-tokens.max}: each takes memory, and time whenever one is created. */
    static final int MAX_CREATED_TOKENS = 5000;
    private static final Set<String> RATE_LIMIT_KEYS = Set.of("burst", "rps");

    public final Map<String, TokenPolicy> policies = new LinkedHashMap<>();

    public static final class TokenPolicy {
        /** {@link #defaultExpiry} when {@code default-expiry} is not a number of seconds. */
        public static final long INVALID_EXPIRY = -1L;

        public String id;
        /** Seconds, 0 = never, or {@link #INVALID_EXPIRY}: tokens then need an explicit expiry. */
        public long defaultExpiry = 0L;
        public final List<String> permissions = new ArrayList<>();
        /** Where its tokens may connect from, besides the filter of security.yaml; {@code null} = anywhere. */
        public List<String> allowedIps;
        /** Replaces the {@code per-token} limit of security.yaml; {@code null} = that one. */
        public RateLimits.Bucket rateLimit;
        /** What its tokens may run through /server/run; {@code null} = everything. */
        public AllowedCommands allowedCommands;

        /** How many tokens can be in use that go back to one token of this policy. */
        public int maxCreated = TokenManager.MAX_MINTED;
        /**
         * The limit that each token created with one of this policy has for itself, unless a lower one was asked
         * for; {@code null} = they all share the limit of the one they go back to.
         */
        public RateLimits.Bucket createdRateLimit;
        /** Where created tokens may connect from instead of {@link #allowedIps}; {@code null} = the same. */
        public List<String> createdAllowedIps;

        /** Whether {@code token}, which has this policy, may be used from there. */
        public boolean allowsAddress(TokenManager.Token token, String ip) {
            List<String> allowed = addresses(token);
            return allowed == null || IpMatcher.matchesAny(allowed, ip);
        }

        /** Where {@code token} may connect from; {@code null} = anywhere. */
        public List<String> addresses(TokenManager.Token token) {
            return token.mintedBy != null && createdAllowedIps != null ? createdAllowedIps : allowedIps;
        }
    }

    public TokenPolicy getPolicy(String policyId) {
        if (policyId == null || policyId.isBlank()) return null;
        return policies.get(policyId);
    }

    public boolean hasPolicy(String policyId) {
        return getPolicy(policyId) != null;
    }

    /** No policies at all, so no permissions for any token that relies on one. */
    public static TokensConfig empty() {
        return new TokensConfig();
    }

    /**
     * Reads {@code policies.yaml}; a missing file has no policies.
     *
     * @throws IOException the file can't be read or is invalid. Callers must not fall back to
     *                     anything that grants more than the administrator configured
     */
    public static TokensConfig load(Path configDir, Logger logger) throws IOException {
        TokensConfig config = new TokensConfig();
        Path file = configDir.resolve("policies.yaml");
        if (!Files.exists(file)) return config;
        Object loaded;
        try (InputStream in = Files.newInputStream(file)) {
            loaded = Config.yaml().load(in);
        } catch (RuntimeException e) {
            throw new IOException("policies.yaml is not valid YAML: " + e.getMessage(), e);
        }
        if (!(loaded instanceof Map<?, ?> root)) throw new IOException("policies.yaml must be a YAML mapping");
        if (!(root.get("policies") instanceof List<?> list)) throw new IOException("policies.yaml: 'policies' is missing or not a list");

        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw) || raw.get("id") == null || String.valueOf(raw.get("id")).isBlank()) {
                if (logger != null) logger.warn("policies.yaml: skipped an entry without an id");
                continue;
            }
            TokenPolicy policy = new TokenPolicy();
            policy.id = String.valueOf(raw.get("id"));
            policy.defaultExpiry = expiry(raw.get("default-expiry"));
            if (policy.defaultExpiry == TokenPolicy.INVALID_EXPIRY && logger != null) {
                logger.error("policies.yaml: default-expiry of policy '" + policy.id + "' must be a whole number of seconds (0 = never), got '"
                        + raw.get("default-expiry") + "'. Tokens for it need an explicit expiry until this is fixed");
            }
            if (raw.get("permissions") instanceof List<?> permissions) {
                for (Object p : permissions) {
                    if (p == null) continue;
                    String node = String.valueOf(p).trim();
                    policy.permissions.add(node);
                    if (logger != null && !Permissions.isMeaningful(node)) {
                        logger.warn("policies.yaml: policy '" + policy.id + "' grants '" + node
                                + "', which no endpoint checks. Known nodes: " + new TreeSet<>(Permissions.KNOWN));
                    }
                }
            } else if (raw.get("permissions") != null && logger != null) {
                logger.warn("policies.yaml: 'permissions' of policy '" + policy.id + "' is not a list, so it grants nothing");
            }
            if (logger != null && !policy.permissions.contains("*")) {
                for (String wildcard : List.of("server.*", "players.*", "tokens.*")) {
                    Set<String> apart = new TreeSet<>(Permissions.EXPLICIT_ONLY);
                    apart.removeIf(node -> !node.startsWith(wildcard.substring(0, wildcard.length() - 1)));
                    if (!policy.permissions.contains(wildcard) || apart.stream().anyMatch(policy.permissions::contains)) continue;
                    logger.info("policies.yaml: '" + wildcard + "' of policy '" + policy.id + "' does not include "
                            + String.join(", ", apart).replaceFirst(", (?=[^,]*$)", " and ") + "; add them by name if its tokens need them");
                }
            }
            try {
                restrictions(policy, raw);
            } catch (IllegalArgumentException e) {
                throw new IOException("policies.yaml: policy '" + policy.id + "': " + e.getMessage(), e);
            }
            if (config.policies.put(policy.id, policy) != null) {
                throw new IOException("policies.yaml: there is more than one policy '" + policy.id + "', and only one of them could count");
            }
        }
        return config;
    }

    /**
     * The optional settings that take something away from a policy's tokens. A mistake in one
     * makes the file invalid: ignored, it would leave the tokens with more than was meant.
     */
    private static void restrictions(TokenPolicy policy, Map<?, ?> raw) {
        SecurityConfig.requireKnownKeys(raw, KEYS, "");
        if (raw.containsKey("allowed-ips")) policy.allowedIps = SecurityConfig.addresses(raw.get("allowed-ips"), "allowed-ips");
        if (raw.containsKey("allowed-commands")) {
            if (!(raw.get("allowed-commands") instanceof List<?> names)) throw new IllegalArgumentException("allowed-commands must be a list, for example [list, say]");
            try {
                policy.allowedCommands = AllowedCommands.parse(names);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("allowed-commands: " + e.getMessage(), e);
            }
        }
        if (raw.containsKey("rate-limit")) policy.rateLimit = rateLimit(raw.get("rate-limit"), "rate-limit");
        if (raw.containsKey("created-tokens")) {
            if (!(raw.get("created-tokens") instanceof Map<?, ?> created)) throw new IllegalArgumentException("created-tokens must have " + String.join(", ", new TreeSet<>(CREATED_TOKENS_KEYS)));
            SecurityConfig.requireKnownKeys(created, CREATED_TOKENS_KEYS, "created-tokens.");
            if (created.containsKey("max")) {
                policy.maxCreated = positive(created.get("max"), "created-tokens.max");
                if (policy.maxCreated > MAX_CREATED_TOKENS) throw new IllegalArgumentException("created-tokens.max must be at most " + MAX_CREATED_TOKENS);
            }
            if (created.containsKey("rate-limit")) policy.createdRateLimit = rateLimit(created.get("rate-limit"), "created-tokens.rate-limit");
            if (created.containsKey("allowed-ips")) policy.createdAllowedIps = SecurityConfig.addresses(created.get("allowed-ips"), "created-tokens.allowed-ips");
        }
    }

    private static RateLimits.Bucket rateLimit(Object value, String name) {
        if (!(value instanceof Map<?, ?> limit)) throw new IllegalArgumentException(name + " must have 'burst' and 'rps'");
        SecurityConfig.requireKnownKeys(limit, RATE_LIMIT_KEYS, name + ".");
        return new RateLimits.Bucket(positive(limit.get("burst"), name + ".burst"), positive(limit.get("rps"), name + ".rps"));
    }

    private static int positive(Object value, String name) {
        if (value instanceof Integer number && number > 0) return number;
        throw new IllegalArgumentException(name + " must be a whole number above 0, got '" + value + "'");
    }

    private static long expiry(Object value) {
        if (value == null) return 0L;
        try {
            long seconds = Long.parseLong(String.valueOf(value).trim());
            return seconds < 0L || seconds > TokenManager.MAX_EXPIRY_SECONDS ? TokenPolicy.INVALID_EXPIRY : seconds;
        } catch (NumberFormatException e) {
            return TokenPolicy.INVALID_EXPIRY;
        }
    }

    private TokensConfig() {}
}
