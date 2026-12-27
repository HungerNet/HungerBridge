package com.hungerbridge.common.security;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** The {@code rate-limits} of security.yaml: per address, per token, and for {@code /pickup}. */
public record RateLimits(Bucket perIp, Bucket perToken, Bucket pickup) {

    /** {@code burst} requests at once, {@code rps} per second after that. Not limited if either is 0. */
    public record Bucket(int burst, int rps) {

        public boolean isUnlimited() {
            return burst <= 0 || rps <= 0;
        }

        /** The lower of both, number by number; this one if {@code other} is {@code null}. */
        public Bucket atMost(Bucket other) {
            if (other == null || other.isUnlimited()) return this;
            return isUnlimited() ? other : new Bucket(Math.min(burst, other.burst), Math.min(rps, other.rps));
        }

        public boolean isWithin(Bucket other) {
            return other.isUnlimited() || !isUnlimited() && burst <= other.burst && rps <= other.rps;
        }
    }

    public static final RateLimits DEFAULT = new RateLimits(new Bucket(20, 10), new Bucket(10, 5), new Bucket(5, 2));

    /**
     * What is missing has its default, and so does what is not a whole number from 0 up: only a
     * 0 switches a limit off, never a mistake.
     *
     * @param warn takes a message for the server's admin about each mistake
     */
    public static RateLimits parse(Map<String, Object> security, Consumer<String> warn) {
        Map<?, ?> limits = mapping(security.get("rate-limits"), "rate-limits", Set.of("per-ip", "per-token", "pickup"), warn);
        return new RateLimits(
                bucket(limits, "per-ip", DEFAULT.perIp, warn),
                bucket(limits, "per-token", DEFAULT.perToken, warn),
                bucket(limits, "pickup", DEFAULT.pickup, warn));
    }

    private static Bucket bucket(Map<?, ?> limits, String limit, Bucket fallback, Consumer<String> warn) {
        String name = "rate-limits." + limit;
        Map<?, ?> bucket = mapping(limits.get(limit), name, Set.of("burst", "rps"), warn);
        return new Bucket(number(bucket.get("burst"), name + ".burst", fallback.burst, warn), number(bucket.get("rps"), name + ".rps", fallback.rps, warn));
    }

    private static int number(Object value, String name, int fallback, Consumer<String> warn) {
        if (value == null) return fallback;
        if (value instanceof Integer number && number >= 0) return number;
        warn.accept(name + " must be a whole number (0 = no limit), got '" + value + "'; using " + fallback);
        return fallback;
    }

    private static Map<?, ?> mapping(Object value, String name, Set<String> known, Consumer<String> warn) {
        if (value == null) return Map.of();
        String settings = String.join(", ", new TreeSet<>(known));
        if (!(value instanceof Map<?, ?> map)) {
            warn.accept(name + " must have " + settings + ", got '" + value + "'; using the defaults");
            return Map.of();
        }
        for (Object key : map.keySet()) {
            if (!known.contains(String.valueOf(key))) warn.accept("unknown setting '" + name + "." + key + "' is ignored. Known are " + settings);
        }
        return map;
    }
}
