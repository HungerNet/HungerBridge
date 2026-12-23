package com.hungerbridge.common;

import com.hungerbridge.common.security.TokenManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The settings of {@code security.yaml}. Every invalid or missing value falls back to the
 * stricter default.
 *
 * @param ips            entries of the IP filter
 * @param blacklist      true: {@code ips} are denied; false: only {@code ips} are allowed
 * @param trustedProxies peers whose {@code clientIpHeader} names the real client
 * @param minAuthVersion oldest accepted signature version (see ENDPOINTS.md)
 */
public record SecurityConfig(List<String> ips, boolean blacklist, List<String> trustedProxies, String clientIpHeader,
                             long skewSeconds, int minAuthVersion, TokenManager.RateLimitSettings rateLimits) {

    static final List<String> LOCALHOST = List.of("127.0.0.1", "::1");

    public static SecurityConfig defaults() {
        return parse(null, null);
    }

    static SecurityConfig parse(Map<String, Object> root, Logger logger) {
        Map<String, Object> yaml = root == null ? Map.of() : root;
        List<String> ips = LOCALHOST;
        boolean blacklist = false;
        if (yaml.get("ips") instanceof Map<?, ?> node) {
            if (node.get("list") instanceof List<?>) ips = strings(node.get("list"));
            String mode = node.get("mode") == null ? "whitelist" : String.valueOf(node.get("mode")).trim().toLowerCase(Locale.ROOT);
            blacklist = mode.equals("blacklist");
            if (!blacklist && !mode.equals("whitelist")) warn(logger, "ips.mode must be whitelist or blacklist, got '" + mode + "'; using whitelist");
        }
        long skew = TokenManager.DEFAULT_SKEW_SECONDS;
        if (yaml.get("skew-seconds") != null) {
            long value = number(yaml.get("skew-seconds"));
            if (value > 0L) skew = value;
            else warn(logger, "skew-seconds must be a positive number; using " + skew);
        }
        int minAuthVersion = 1;
        if (yaml.get("min-auth-version") != null) {
            long value = number(yaml.get("min-auth-version"));
            minAuthVersion = value == 1L ? 1 : 2;
            if (value != 1L && value != 2L) warn(logger, "min-auth-version must be 1 or 2; using 2");
        }
        String header = yaml.get("client-ip-header") == null ? "" : String.valueOf(yaml.get("client-ip-header")).trim();
        return new SecurityConfig(List.copyOf(ips), blacklist, List.copyOf(strings(yaml.get("trusted-proxies"))),
                header.isEmpty() ? "X-Forwarded-For" : header, skew, minAuthVersion, TokenManager.parseRateLimits(yaml));
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) out.add(String.valueOf(item).trim());
            }
        }
        return out;
    }

    private static long number(Object value) {
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static void warn(Logger logger, String message) {
        if (logger != null) logger.warn("security.yaml: " + message);
    }
}
