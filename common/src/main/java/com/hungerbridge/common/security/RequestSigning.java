package com.hungerbridge.common.security;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * What a client signs and how: the canonical forms of path, query and body, HMAC-SHA256, and
 * the derivation of a token's key. Pure functions; {@code protocol-vectors.json} pins them, and
 * HungerBridgePy has the same ones.
 */
public final class RequestSigning {

    private static final String HEX = "0123456789ABCDEF";

    private RequestSigning() {}

    public static String canonicalRequest(String method, String path, String timestamp, String nonce, String body) {
        String normalizedMethod = method == null ? "" : method.trim().toUpperCase(java.util.Locale.ROOT);
        String normalizedPath = normalizePath(path);
        String canonicalBody = canonicalizeBody(body);
        return normalizedMethod + "\n" + normalizedPath + "\n" + timestamp + "\n" + nonce + "\n" + canonicalBody;
    }

    /**
     * The query string as signature version 2 covers it: each {@code key=value} percent-decoded
     * (UTF-8, {@code +} is a literal plus), sorted by key then value (UTF-16 order), encoded
     * again with only the RFC 3986 unreserved characters left as they are. Empty without a query.
     *
     * @throws IllegalArgumentException an invalid percent escape
     */
    public static String canonicalQuery(String rawQuery) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> p : queryParameters(rawQuery)) {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(percentEncode(p.getKey())).append('=').append(percentEncode(p.getValue()));
        }
        return sb.toString();
    }

    /**
     * The decoded parameters of a query in the order of {@link #canonicalQuery}, the one that is
     * signed: anybody on the way can change the order in which they arrive.
     *
     * @throws IllegalArgumentException an invalid percent escape
     */
    public static List<Map.Entry<String, String>> queryParameters(String rawQuery) {
        List<Map.Entry<String, String>> parameters = new java.util.ArrayList<>();
        if (rawQuery == null) return parameters;
        for (String item : rawQuery.split("&")) {
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            parameters.add(Map.entry(percentDecode(eq < 0 ? item : item.substring(0, eq)), eq < 0 ? "" : percentDecode(item.substring(eq + 1))));
        }
        parameters.sort(Map.Entry.<String, String>comparingByKey().thenComparing(Map.Entry.comparingByValue()));
        return parameters;
    }

    private static String percentDecode(String s) {
        return java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String percentEncode(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~') sb.append(c);
            else sb.append('%').append(HEX.charAt(c >> 4)).append(HEX.charAt(c & 0xf));
        }
        return sb.toString();
    }

    public static String hmacHex(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return bytesToHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build HMAC", e);
        }
    }

    public static String normalizePath(String path) {
        String normalized = path == null ? "/" : path.trim();
        if (normalized.isEmpty()) return "/";
        if (normalized.startsWith("http://") || normalized.startsWith("https://")) {
            try {
                java.net.URI uri = java.net.URI.create(normalized);
                normalized = uri.getPath();
            } catch (Exception ignored) {
                normalized = normalized.replaceFirst("^[^/]+://[^/]+", "");
            }
        }
        normalized = normalized.split("\\?", 2)[0].split("#", 2)[0];
        if (normalized.isEmpty()) return "/";
        if (!normalized.startsWith("/")) normalized = "/" + normalized;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? "/" : normalized;
    }

    public static String canonicalizeBody(String body) {
        if (body == null || body.isBlank()) return "";
        String trimmed = body.trim();
        try {
            JsonElement element = JsonParser.parseString(trimmed);
            return canonicalizeJson(element);
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    public static String canonicalizeJson(JsonElement element) {
        if (element == null || element.isJsonNull()) return "null";
        if (element.isJsonPrimitive()) {
            var prim = element.getAsJsonPrimitive();
            if (prim.isString()) {
                return quoteJsonString(prim.getAsString());
            }
            // numbers and booleans: rely on GSON representation
            return prim.toString();
        }
        if (element.isJsonArray()) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (JsonElement child : element.getAsJsonArray()) {
                if (!first) sb.append(',');
                sb.append(canonicalizeJson(child));
                first = false;
            }
            sb.append(']');
            return sb.toString();
        }
        Map<String, JsonElement> sorted = new java.util.TreeMap<>();
        for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, JsonElement> entry : sorted.entrySet()) {
            if (!first) sb.append(',');
            sb.append(quoteJsonString(entry.getKey()));
            sb.append(':');
            sb.append(canonicalizeJson(entry.getValue()));
            first = false;
        }
        sb.append('}');
        return sb.toString();
    }

    // Quote a Java string using JSON string escaping and ensure ASCII output
    private static String quoteJsonString(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c > 0x7f) {
                        sb.append("\\u");
                        for (int shift = 12; shift >= 0; shift -= 4) sb.append(Character.forDigit(c >> shift & 0xf, 16));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    public static boolean constantTimeEqualsHex(String expected, String actual) {
        if (expected == null || actual == null) return expected == null && actual == null;
        byte[] a = expected.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        byte[] b = actual.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    public static byte[] deriveSecret(byte[] masterKey, byte[] salt, String id) {
        if (masterKey == null || salt == null || id == null) throw new IllegalArgumentException("masterKey, salt and id are required");
        return hkdfExpand(hkdfExtract(masterKey, salt), id.getBytes(StandardCharsets.UTF_8), 32);
    }

    private static byte[] hkdfExtract(byte[] ikm, byte[] salt) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt == null ? new byte[32] : salt, "HmacSHA256"));
            return mac.doFinal(ikm);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] hkdfExpand(byte[] prk, byte[] info, int len) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            byte[] result = new byte[len];
            byte[] t = new byte[0];
            int loc = 0;
            int i = 1;
            while (loc < len) {
                mac.update(t);
                mac.update(info);
                mac.update((byte) i);
                t = mac.doFinal();
                int copy = Math.min(t.length, len - loc);
                System.arraycopy(t, 0, result, loc, copy);
                loc += copy;
                i++;
            }
            return result;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static byte[] hexToBytes(String s) {
        int len = s.length();
        byte[] data = new byte[len/2];
        for (int i = 0; i < len; i += 2) data[i/2] = (byte) ((Character.digit(s.charAt(i), 16) << 4) + Character.digit(s.charAt(i+1), 16));
        return data;
    }

    public static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
