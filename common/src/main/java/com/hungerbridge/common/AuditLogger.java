package com.hungerbridge.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Audit log of API requests, {@code logs/<yyyyMMdd>.audit.log}. Written outside the normal
 * logger so that nothing that changes console output can silence it.
 *
 * <ul>
 *   <li>One entry is one line: everything a client controls is escaped ({@link #quote}).</li>
 *   <li>Commands are written in full. Only the value of a {@code secret=...} style pair is
 *       redacted, so mentioning such a word can't hide a command.</li>
 *   <li>{@code token_id} is an authenticated token. An id that was only claimed is
 *       {@code claimed_id}.</li>
 *   <li>Requests without valid credentials can't fill the disk: rejected ones are summarized
 *       per address and minute ({@link #logRejected}), and all unauthenticated entries together
 *       are limited to {@value #UNAUTHENTICATED_BYTES_PER_DAY} bytes a day.</li>
 * </ul>
 */
public final class AuditLogger {

    static final long UNAUTHENTICATED_BYTES_PER_DAY = 20L * 1024 * 1024;
    private static final int MAX_VALUE = 256;
    private static final int MAX_PARAMS = 16;
    private static final int MAX_REJECTED_KEYS = 1024;
    private static final long MINUTE_NANOS = 60_000_000_000L;

    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_./:@%+-]+");
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "(?i)((?:passkey|password|passwd|secret|token|signature|authorization|cookie)=)[^\\s,;&\\]}\"']+");
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)secret|pass|token|key|signature|cookie|authorization");

    private static final class Rejected {
        long windowStart;
        long suppressed;
    }

    private static final Object LOCK = new Object();
    private static final Map<String, Rejected> REJECTED = new HashMap<>();
    private static Path budgetFile;
    private static long budgetUsed;
    private static long lastFailureReport;
    private static boolean failureReported;
    private static volatile Logger failureLog;

    private AuditLogger() {}

    /** Called when a bridge starts. {@code logger} is told when the audit log fails (at most once a minute). */
    static void start(Logger logger) {
        synchronized (LOCK) {
            failureLog = logger;
            REJECTED.clear();
            failureReported = false;
        }
    }

    /**
     * One finished request.
     *
     * @param tokenId   the authenticated token, or {@code null}
     * @param claimedId the unverified token id of an unauthenticated request, or {@code null}
     */
    public static void logRequest(Path configDir, String endpoint, String method, String remoteIp, String tokenId, String claimedId,
                                  Map<String, String> params, String result) {
        if (endpoint == null || endpoint.isBlank()) return;
        Map<String, String> safe = new LinkedHashMap<>();
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (safe.size() >= MAX_PARAMS) {
                    safe.put("...", (params.size() - MAX_PARAMS) + " more");
                    break;
                }
                if (e.getKey() != null) safe.put(shorten(e.getKey()), shorten(redact(e.getValue(), e.getKey())));
            }
        }
        write(configDir, line(endpoint, method, remoteIp, tokenId, claimedId, safe, result), tokenId != null);
    }

    /** A command about to run, in full. */
    public static void logRun(Path configDir, String endpoint, String method, String remoteIp, String tokenId, String command, String result) {
        write(configDir, line(endpoint, method, remoteIp, tokenId, null, Map.of("command", redact(command, null)), result), true);
    }

    /**
     * A request refused before authentication (address filter, rate limit): one entry per
     * address, reason and minute, with the number of entries left out since the last one.
     */
    public static void logRejected(Path configDir, String endpoint, String method, String remoteIp, String claimedId, String result) {
        long suppressed;
        synchronized (LOCK) {
            long now = System.nanoTime();
            String key = result + ' ' + remoteIp;
            Rejected r = REJECTED.get(key);
            if (r == null) {
                if (REJECTED.size() >= MAX_REJECTED_KEYS) REJECTED.values().removeIf(old -> now - old.windowStart > MINUTE_NANOS);
                if (REJECTED.size() >= MAX_REJECTED_KEYS) return;
                r = new Rejected();
                REJECTED.put(key, r);
            } else if (now - r.windowStart <= MINUTE_NANOS) {
                r.suppressed++;
                return;
            }
            suppressed = r.suppressed;
            r.windowStart = now;
            r.suppressed = 0L;
        }
        String line = line(endpoint == null ? "unknown" : endpoint, method, remoteIp, null, claimedId, Map.of(), result);
        write(configDir, suppressed == 0L ? line : line + " similar_requests_before=" + suppressed, false);
    }

    private static String line(String endpoint, String method, String remoteIp, String tokenId, String claimedId, Map<String, String> params, String result) {
        StringBuilder sb = new StringBuilder(160);
        sb.append(DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
                .append(" method=").append(value(shorten(method)))
                .append(" endpoint=").append(value(shorten(endpoint)))
                .append(" remote_ip=").append(value(remoteIp))
                .append(" token_id=").append(tokenId == null ? "-" : value(tokenId));
        if (tokenId == null && claimedId != null && !claimedId.isBlank()) sb.append(" claimed_id=").append(quote(shorten(claimedId)));
        sb.append(" params={");
        String separator = "";
        for (Map.Entry<String, String> e : params.entrySet()) {
            sb.append(separator).append(quote(e.getKey())).append(':').append(quote(e.getValue()));
            separator = ",";
        }
        return sb.append("} result=").append(value(result)).toString();
    }

    private static void write(Path configDir, String line, boolean authenticated) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        Path dir = configDir != null ? configDir.resolve("logs") : Path.of("HungerBridge", "logs");
        Path file = dir.resolve(FILE_DATE.format(Instant.now()) + ".audit.log");
        synchronized (LOCK) {
            try {
                PrivateFiles.createDirectory(dir);
                PrivateFiles.createFile(file);
                if (!authenticated) {
                    if (!file.equals(budgetFile)) {
                        budgetFile = file;
                        budgetUsed = 0L;
                    }
                    if (budgetUsed > UNAUTHENTICATED_BYTES_PER_DAY) return;
                    budgetUsed += bytes.length;
                    if (budgetUsed > UNAUTHENTICATED_BYTES_PER_DAY) {
                        bytes = (DateTimeFormatter.ISO_INSTANT.format(Instant.now())
                                + " notice=\"daily limit reached: no more unauthenticated requests in this file\"\n").getBytes(StandardCharsets.UTF_8);
                    }
                }
                Files.write(file, bytes, StandardOpenOption.APPEND);
            } catch (IOException e) {
                reportFailure(file, e);
            }
        }
    }

    /** The request continues without its entry, but the administrator must know. */
    private static void reportFailure(Path file, IOException e) {
        long now = System.nanoTime();
        Logger log = failureLog;
        if (log == null || failureReported && now - lastFailureReport < MINUTE_NANOS) return;
        failureReported = true;
        lastFailureReport = now;
        log.error("API requests are not being audited, cannot write " + file + ": " + e);
    }

    private static String shorten(String value) {
        if (value == null || value.length() <= MAX_VALUE) return value;
        return value.substring(0, MAX_VALUE) + "...(" + (value.length() - MAX_VALUE) + " more characters)";
    }

    private static String redact(String value, String key) {
        if (value == null) return "";
        if (key != null && SECRET_KEY.matcher(key).find()) return "[REDACTED]";
        return SECRET_PAIR.matcher(value).replaceAll("$1[REDACTED]");
    }

    private static String value(String text) {
        if (text == null) return "unknown";
        return PLAIN.matcher(text).matches() ? text : quote(text);
    }

    /** {@code text} in double quotes; everything that is not visible on one line is a \\u escape. */
    static String quote(String text) {
        if (text == null) return "\"\"";
        StringBuilder sb = new StringBuilder(text.length() + 2).append('"');
        text.codePoints().forEach(c -> {
            int type = Character.getType(c);
            if (c == '"' || c == '\\') {
                sb.append('\\').append((char) c);
            } else if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR || type == Character.UNASSIGNED) {
                for (char unit : Character.toChars(c)) sb.append(String.format("\\u%04x", (int) unit));
            } else {
                sb.appendCodePoint(c);
            }
        });
        return sb.append('"').toString();
    }
}
