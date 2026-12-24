package com.hungerbridge.common.stream;

import com.hungerbridge.common.log.LineFormat;

import java.util.regex.Pattern;

/**
 * The console log of this JVM. A message longer than {@value #MAX_TEXT} characters is cut, and
 * pickup passkeys are redacted before an event is stored or sent.
 */
public final class LogDistributor extends EventLog<LogEvent> {

    /** Characters kept of one message, and of one stack trace. */
    static final int MAX_TEXT = 32 * 1024;

    private static final Pattern PASSKEY = Pattern.compile("(?i)(passkey=)[0-9a-f]+");
    private static final LogDistributor INSTANCE = new LogDistributor();

    private LogDistributor() {}

    public static LogDistributor get() {
        return INSTANCE;
    }

    public LogEvent publish(long time, String level, String thread, String logger, String message, String throwable) {
        String safeMessage = cut(redact(message == null ? "" : message));
        String safeThrowable = throwable == null ? null : cut(redact(throwable));
        String line = LineFormat.format(time, level, thread, logger, safeMessage, safeThrowable);
        return append(seq -> new LogEvent(seq, time, level, thread, logger, safeMessage, safeThrowable, line));
    }

    private static String cut(String text) {
        if (text.length() <= MAX_TEXT) return text;
        int end = Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT;
        return text.substring(0, end) + "... [" + (text.length() - end) + " more characters]";
    }

    static String redact(String text) {
        return text.indexOf('=') >= 0 ? PASSKEY.matcher(text).replaceAll("$1[REDACTED]") : text;
    }
}
