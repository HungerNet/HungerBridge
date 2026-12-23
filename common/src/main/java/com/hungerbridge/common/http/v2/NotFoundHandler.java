package com.hungerbridge.common.http.v2;

import com.hungerbridge.common.Config;
import com.hungerbridge.common.http.HttpUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;

/** Catch-all for unknown paths: JSON 404 instead of the JDK's HTML page. */
public final class NotFoundHandler implements HttpHandler {

    private final Config config;

    public NotFoundHandler(Config config) {
        this.config = config;
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        if (!HttpUtil.allowAddress(ex, config)) return;
        // The body is not read: it can be endless. The JDK drains a small rest on close.
        HttpUtil.unknownEndpoint(ex, config);
    }
}
