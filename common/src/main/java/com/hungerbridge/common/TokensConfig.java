package com.hungerbridge.common;

import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.TokenManager;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The policies of {@code policies.yaml}. Only what the file says exists: there are no built-in
 * policies, so a token whose policy is missing has no permissions.
 */
public final class TokensConfig {
    public final Map<String, TokenPolicy> policies = new LinkedHashMap<>();

    public static final class TokenPolicy {
        /** {@link #defaultExpiry} when {@code default-expiry} is not a number of seconds. */
        public static final long INVALID_EXPIRY = -1L;

        public String id;
        /** Seconds, 0 = never, or {@link #INVALID_EXPIRY}: tokens then need an explicit expiry. */
        public long defaultExpiry = 0L;
        public final List<String> permissions = new ArrayList<>();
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
            loaded = new Yaml().load(in);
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
            if (logger != null && policy.permissions.contains("server.*") && !policy.permissions.contains("*")
                    && Permissions.EXPLICIT_ONLY.stream().noneMatch(policy.permissions::contains)) {
                logger.info("policies.yaml: 'server.*' of policy '" + policy.id + "' does not include "
                        + String.join(" and ", new TreeSet<>(Permissions.EXPLICIT_ONLY)) + "; add them by name if its tokens need them");
            }
            config.policies.put(policy.id, policy);
        }
        return config;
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
