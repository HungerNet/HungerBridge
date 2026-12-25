package com.hungerbridge.common.security;

import java.net.InetAddress;
import java.util.StringTokenizer;

/**
 * Minimal IP/CIDR matcher supporting IPv4 CIDR (e.g. 192.0.2.0/24) and exact IPs.
 */
public final class IpMatcher {
    /** Longer than any address, zone included. The pattern takes quadratic time, and a header can have hundreds of thousands of characters. */
    private static final int MAX_LENGTH = 100;

    /** Characters of IPv4/IPv6 literals, so that checking one never asks a name server. */
    private static final java.util.regex.Pattern LITERAL =
            java.util.regex.Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*(%[0-9A-Za-z_.-]+)?");

    /** True for an IPv4 or IPv6 address (not a host name). */
    public static boolean isAddress(String ip) {
        if (ip == null || ip.length() > MAX_LENGTH || !LITERAL.matcher(ip).matches()) return false;
        try {
            InetAddress.getByName(ip);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** True for what {@link #matches} understands: an address, or a range such as {@code 192.0.2.0/24}. */
    public static boolean isPattern(String pattern) {
        if (pattern == null) return false;
        int slash = pattern.indexOf('/');
        if (slash < 0) return isAddress(pattern);
        String base = pattern.substring(0, slash);
        String prefix = pattern.substring(slash + 1);
        if (!isAddress(base) || !prefix.matches("[0-9]{1,3}")) return false;
        try {
            return Integer.parseInt(prefix) <= InetAddress.getByName(base).getAddress().length * 8;
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    /** What one client controls: an IPv4 address or an IPv6 /64, or {@code unknown} if {@code ip} is no address. */
    public static String client(String ip) {
        if (!isAddress(ip)) return "unknown";
        try {
            InetAddress address = InetAddress.getByName(ip);
            byte[] bytes = address.getAddress();
            if (bytes.length != 16) return address.getHostAddress();
            java.util.Arrays.fill(bytes, 8, 16, (byte) 0);
            return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
        } catch (java.net.UnknownHostException e) {
            return "unknown";
        }
    }

    public static boolean matchesAny(java.util.List<String> patterns, String ip) {
        for (String pattern : patterns) {
            if (matches(pattern, ip)) return true;
        }
        return false;
    }

    public static boolean matches(String pattern, String ip) {
        if (pattern == null || ip == null) return false;
        pattern = pattern.trim();
        try {
            if (pattern.contains("/")) {
                StringTokenizer st = new StringTokenizer(pattern, "/");
                String base = st.nextToken();
                int prefix = Integer.parseInt(st.nextToken());
                byte[] baseBytes = InetAddress.getByName(base).getAddress();
                byte[] ipBytes = InetAddress.getByName(ip).getAddress();

                // prefix must be within bounds for the address family
                int maxBits = baseBytes.length * 8;
                if (prefix < 0 || prefix > maxBits) return false;

                int fullBytes = prefix / 8;
                int remBits = prefix % 8;

                // lengths must match (no automatic IPv4-mapped handling)
                if (baseBytes.length != ipBytes.length) return false;

                // compare full bytes
                for (int i = 0; i < fullBytes; i++) {
                    if ((baseBytes[i] & 0xFF) != (ipBytes[i] & 0xFF)) return false;
                }

                if (remBits > 0) {
                    int mask = (0xFF << (8 - remBits)) & 0xFF;
                    int idx = fullBytes;
                    if (idx >= baseBytes.length) return false;
                    if (((baseBytes[idx] & mask) != (ipBytes[idx] & mask))) return false;
                }

                return true;
            } else {
                InetAddress wanted = InetAddress.getByName(pattern);
                InetAddress actual = InetAddress.getByName(ip);
                // A link-local address arrives as fe80::1%eth0; without an interface the pattern means any.
                return pattern.contains("%") ? wanted.getHostAddress().equals(actual.getHostAddress())
                        : java.util.Arrays.equals(wanted.getAddress(), actual.getAddress());
            }
        } catch (Exception e) {
            return false;
        }
    }
}
