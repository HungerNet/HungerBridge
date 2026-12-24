package com.hungerbridge.common;

import com.hungerbridge.common.security.IpMatcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
 *   <li>Requests without valid credentials can neither fill the disk nor hide: each minute lists
 *       a few per client and result, and {@link #endMinute} adds how many more there were. That
 *       is at most about 20 MiB a day. There is no daily limit, because whoever used it up would go
 *       unnoticed for the rest of the day.</li>
 * </ul>
 */
public final class AuditLogger {

    /** Unauthenticated requests listed per minute, all clients together. */
    static final int LISTED_BYTES_PER_MINUTE = 8 * 1024;
    /** Clients (times results) counted separately per minute; the rest are {@code other}. */
    static final int MAX_SOURCES = 40;
    /** Unauthenticated requests listed per minute, client and result. */
    static final int LISTED_PER_SOURCE = 5;
    private static final int MAX_VALUE = 256;
    private static final int MAX_PARAMS = 16;
    /** Of an unauthenticated request; a token id has at most 128 characters. */
    private static final int MAX_BRIEF = 128;
    private static final long MINUTE_NANOS = 60_000_000_000L;

    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_./:@%+-]+");
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "(?i)((?:passkey|password|passwd|secret|token|signature|authorization|cookie)=)[^\\s,;&\\]}\"']+");
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)secret|pass|token|key|signature|cookie|authorization");

    /** The unauthenticated requests of one client with one result in the current minute. */
    private static final class Source {
        final Path configDir;
        final String client;
        final String result;
        int listed;
        long unlisted;

        Source(Path configDir, String client, String result) {
            this.configDir = configDir;
            this.client = client;
            this.result = result;
        }
    }

    private static final Object LOCK = new Object();
    private static final Map<String, Source> SOURCES = new LinkedHashMap<>();
    private static int listedBytes;
    private static long lastFailureReport;
    private static boolean failureReported;
    private static volatile Logger failureLog;

    private AuditLogger() {}

    /** Called when a bridge starts. {@code logger} is told when the audit log fails (at most once a minute). */
    static void start(Logger logger) {
        synchronized (LOCK) {
            failureLog = logger;
            SOURCES.clear();
            listedBytes = 0;
            failureReported = false;
        }
    }

    /** One finished request of the authenticated token {@code tokenId}. */
    public static void logRequest(Path configDir, String endpoint, String method, String remoteIp, String tokenId,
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
        write(configDir, line(endpoint, method, remoteIp, tokenId, null, safe, result));
    }

    /** A command about to run, in full. */
    public static void logRun(Path configDir, String endpoint, String method, String remoteIp, String tokenId, String command, String result) {
        write(configDir, line(endpoint, method, remoteIp, tokenId, null, Map.of("command", redactCommand(command)), result));
    }

    /** A request refused before authentication (address filter, rate limit); one is listed per minute and client. */
    public static void logRejected(Path configDir, String endpoint, String method, String remoteIp, String claimedId, String result) {
        logLimited(configDir, endpoint, method, remoteIp, claimedId, result, 1);
    }

    /**
     * A finished request without valid credentials. Its query and body aren't kept: what such a
     * client sends proves nothing.
     *
     * @param claimedId the unverified token id, or {@code null}
     */
    public static void logUnauthenticated(Path configDir, String endpoint, String method, String remoteIp, String claimedId, String result) {
        logLimited(configDir, endpoint, method, remoteIp, claimedId, result, LISTED_PER_SOURCE);
    }

    private static void logLimited(Path configDir, String endpoint, String method, String remoteIp, String claimedId, String result, int maxListed) {
        String entry = line(endpoint == null ? "unknown" : brief(endpoint), brief(method), remoteIp, null, brief(claimedId), Map.of(), result);
        String client = IpMatcher.client(remoteIp);
        synchronized (LOCK) {
            if (!SOURCES.containsKey(client + ' ' + result) && SOURCES.size() >= MAX_SOURCES) client = "other";
            Source source = SOURCES.get(client + ' ' + result);
            if (source == null) {
                source = new Source(configDir, client, result);
                SOURCES.put(client + ' ' + result, source);
            }
            if (source.listed >= maxListed || listedBytes + entry.length() > LISTED_BYTES_PER_MINUTE) {
                source.unlisted++;
                return;
            }
            source.listed++;
            listedBytes += entry.length();
            write(configDir, entry);
        }
    }

    /** Called every minute and when the bridge stops: writes how many requests were not listed, and starts over. */
    static void endMinute() {
        synchronized (LOCK) {
            for (Source source : SOURCES.values()) {
                if (source.unlisted == 0L) continue;
                write(source.configDir, DateTimeFormatter.ISO_INSTANT.format(Instant.now()) + " remote_ip=" + value(source.client)
                        + " token_id=- unlisted_requests=" + source.unlisted + " result=" + value(source.result));
            }
            SOURCES.clear();
            listedBytes = 0;
        }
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

    private static void write(Path configDir, String line) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        Path dir = configDir != null ? configDir.resolve("logs") : Path.of("HungerBridge", "logs");
        Path file = dir.resolve(FILE_DATE.format(Instant.now()) + ".audit.log");
        synchronized (LOCK) {
            try {
                PrivateFiles.createDirectory(dir);
                PrivateFiles.createFile(file);
                Files.write(file, bytes, StandardOpenOption.APPEND);
            } catch (IOException | RuntimeException e) { // a failure must not end the timer of endMinute either
                reportFailure(file, e);
            }
        }
    }

    /** The request continues without its entry, but the administrator must know. */
    private static void reportFailure(Path file, Exception e) {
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

    /** Like {@link #shorten}, but by the length in the log, where {@link #quote} may need six characters for one. */
    private static String brief(String value) {
        if (value == null) return null;
        int length = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            length += c < 0x20 || c > 0x7e ? 6 : c == '"' || c == '\\' ? 2 : 1;
            if (length > MAX_BRIEF) return value.substring(0, i) + "...(" + (value.length() - i) + " more characters)";
        }
        return value;
    }

    /** {@code command} as the audit log writes it. */
    public static String redactCommand(String command) {
        return redact(command, null);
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
