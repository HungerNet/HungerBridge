package com.hungerbridge.common.security;

import java.util.Map;

/** The {@code rate-limits} of security.yaml: per address, per token, and for {@code /pickup}. */
public record RateLimits(Bucket perIp, Bucket perToken, Bucket pickup) {

    /** {@code burst} requests at once, {@code rps} per second after that. Not limited if either is 0. */
    public record Bucket(int burst, int rps) {}

    public static final RateLimits DEFAULT = new RateLimits(new Bucket(20, 10), new Bucket(10, 5), new Bucket(5, 2));

    /** Missing values keep their defaults. */
    public static RateLimits parse(Map<String, Object> security) {
        if (!(security.get("rate-limits") instanceof Map<?, ?> limits)) return DEFAULT;
        return new RateLimits(
                bucket(limits.get("per-ip"), DEFAULT.perIp),
                bucket(limits.get("per-token"), DEFAULT.perToken),
                bucket(limits.get("pickup"), DEFAULT.pickup));
    }

    private static Bucket bucket(Object value, Bucket fallback) {
        if (!(value instanceof Map<?, ?> map)) return fallback;
        return new Bucket(
                map.get("burst") instanceof Number burst ? burst.intValue() : fallback.burst,
                map.get("rps") instanceof Number rps ? rps.intValue() : fallback.rps);
    }
}
