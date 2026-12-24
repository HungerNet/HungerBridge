package com.hungerbridge.common;

import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.RateLimits;
import com.hungerbridge.common.security.TokenManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The settings of {@code security.yaml}. A mistake in what decides who may connect makes the file
 * invalid, because there is no safe value to assume: behind a proxy, the default filter without
 * {@code trusted-proxies} admits everyone, and so does a blacklist without its entries. The other
 * settings have a fallback that is safe.
 *
 * @param ips            entries of the IP filter
 * @param blacklist      true: {@code ips} are denied; false: only {@code ips} are allowed
 * @param trustedProxies peers whose {@code clientIpHeader} names the real client
 * @param minAuthVersion oldest accepted signature version (see ENDPOINTS.md)
 */
public record SecurityConfig(List<String> ips, boolean blacklist, List<String> trustedProxies, String clientIpHeader,
                             long skewSeconds, int minAuthVersion, RateLimits rateLimits) {

    private static final List<String> LOCALHOST = List.of("127.0.0.1", "::1");
    private static final Set<String> KEYS =
            Set.of("skew-seconds", "min-auth-version", "rate-limits", "ips", "trusted-proxies", "client-ip-header");
    private static final Set<String> IPS_KEYS = Set.of("mode", "list");

    /** Admits no address at all, for when nobody knows whom the administrator meant to admit. */
    static SecurityConfig refuseEveryone() {
        return new SecurityConfig(List.of(), false, List.of(), "X-Forwarded-For", TokenManager.DEFAULT_SKEW_SECONDS, 2, RateLimits.DEFAULT);
    }

    /** @throws IllegalArgumentException when who may connect is not clear, with a message for the server's admin */
    static SecurityConfig parse(Map<String, Object> yaml, Logger logger) {
        requireKnownKeys(yaml, KEYS, "");
        List<String> ips = LOCALHOST;
        boolean blacklist = false;
        if (yaml.get("ips") != null) {
            if (!(yaml.get("ips") instanceof Map<?, ?> node)) throw new IllegalArgumentException("ips must have 'mode' and 'list'");
            requireKnownKeys(node, IPS_KEYS, "ips.");
            String mode = node.get("mode") == null ? "whitelist" : String.valueOf(node.get("mode")).trim().toLowerCase(Locale.ROOT);
            blacklist = mode.equals("blacklist");
            if (!blacklist && !mode.equals("whitelist")) throw new IllegalArgumentException("ips.mode must be whitelist or blacklist, got '" + mode + "'");
            if (node.get("list") != null) ips = addresses(node.get("list"), "ips.list");
            else if (blacklist) throw new IllegalArgumentException("ips.list is missing, so the blacklist would block nobody. Use 'list: []' if that's intended");
        }
        List<String> trustedProxies = yaml.get("trusted-proxies") == null ? List.of() : addresses(yaml.get("trusted-proxies"), "trusted-proxies");
        String header = yaml.get("client-ip-header") == null ? "" : String.valueOf(yaml.get("client-ip-header")).trim();
        if (!header.matches("[A-Za-z0-9_-]*")) throw new IllegalArgumentException("client-ip-header must be the name of one header, got '" + header + "'");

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
        return new SecurityConfig(ips, blacklist, trustedProxies, header.isEmpty() ? "X-Forwarded-For" : header, skew, minAuthVersion,
                RateLimits.parse(yaml, message -> warn(logger, message)));
    }

    /** A setting under a mistyped name would be ignored without a trace. */
    static void requireKnownKeys(Map<?, ?> node, Set<String> known, String prefix) {
        for (Object key : node.keySet()) {
            if (!known.contains(String.valueOf(key))) {
                throw new IllegalArgumentException("unknown setting '" + prefix + key + "'. Known are " + String.join(", ", new TreeSet<>(known)));
            }
        }
    }

    static List<String> addresses(Object value, String name) {
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException(name + " must be a list, for example [" + value + "]");
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item == null || String.valueOf(item).isBlank()) continue;
            String address = String.valueOf(item).trim();
            if (!IpMatcher.isPattern(address)) throw new IllegalArgumentException(name + ": '" + address + "' is not an IP address or a range such as 192.0.2.0/24");
            out.add(address);
        }
        return List.copyOf(out);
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
