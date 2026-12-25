package com.hungerbridge.common.http.v2;

import com.hungerbridge.common.Config;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.stream.LogDistributor;
import com.hungerbridge.common.stream.LogEvent;
import com.sun.net.httpserver.HttpExchange;

import java.util.function.BiPredicate;

/**
 * {@code GET /server/stream} — the console as {@code log} events with {@code level},
 * {@code thread}, {@code logger}, {@code message} and {@code line}. See {@link SseHandler}.
 */
public final class StreamHandler extends SseHandler<LogEvent> {

    public StreamHandler(Config config, Logger logger) {
        super(config, logger, "/server/stream", Permissions.SERVER_STREAM, LogDistributor.get());
    }

    @Override
    BiPredicate<LogEvent, Config.Rules> filter(HttpExchange ex) {
        return (event, rules) -> true;
    }
}
