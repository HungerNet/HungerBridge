package com.hungerbridge.common.http.v2;

import com.google.gson.JsonObject;
import com.hungerbridge.common.AuditLogger;
import com.hungerbridge.common.Config;
import com.hungerbridge.common.Json;
import com.hungerbridge.common.Logger;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.http.Workers;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.stream.EventLog;
import com.hungerbridge.common.stream.StreamConnection;
import com.hungerbridge.common.stream.StreamEvent;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * An {@link EventLog} as Server-Sent Events, protocol v2.
 *
 * <pre>
 * retry: 2000
 *
 * id: &lt;epoch&gt;.&lt;seq&gt;              one per event (replay first, then live)
 * event: &lt;type&gt;
 * data: {"seq":..,"time":..,...}
 *
 * event: ready                      once, after the replay
 * data: {"epoch":..,"seq":..,"replayed":..,"gap":false}
 *
 * : keepalive                       every 15 s
 * </pre>
 *
 * Start point: {@code Last-Event-ID: <epoch>.<seq>} resumes after that event (an id from
 * another epoch, i.e. before a server restart, replays everything still buffered);
 * otherwise {@code ?history=N} or {@code ?history=all} replays the newest events (default 0).
 */
abstract class SseHandler<E extends StreamEvent> extends ApiHandler {

    static final String RETRY = "retry: 2000\n\n";
    static final String KEEPALIVE = ": keepalive\n\n";
    private static final int REPLAY_CHUNK = 64 * 1024;

    private final EventLog<E> events;

    SseHandler(Config config, Logger logger, String path, String permission, EventLog<E> events) {
        super(config, logger, path, "GET", permission);
        this.events = events;
    }

    /**
     * Which events this request gets, asked again for every event, with the rules of that moment,
     * because permissions can change while a stream is open. {@code null} if the request was
     * answered with an error.
     */
    abstract BiPredicate<E, Config.Rules> filter(HttpExchange ex) throws IOException;

    @Override
    protected final void handleAuthorized(HttpExchange ex, JsonObject body) throws IOException {
        BiPredicate<E, Config.Rules> wanted = filter(ex);
        if (wanted == null) return;
        EventLog.Resume resume = resume(ex.getRequestHeaders().getFirst("Last-Event-ID"), queryParameter(ex, "history"));
        EventLog.Subscription<E> sub;
        try {
            Config.Rules rules = RequestState.of(ex).rules(config);
            TokenManager.Token token = HttpUtil.authToken(ex);
            sub = events.subscribe(resume, HttpUtil.limitId(token, rules), HttpUtil.hasOwnLimit(token, rules) ? token.limitId() : null);
        } catch (EventLog.TooManyClientsException e) {
            HttpUtil.error(ex, 503, "too_many_clients", e.getMessage(), config);
            return;
        }
        StreamConnection connection = sub.connection();
        connection.attachWriter();
        try {
            // The regular audit entry follows when the stream ends, which can be days later.
            AuditLogger.logRequest(config.getConfigDir(), path(), ex.getRequestMethod(), HttpUtil.remoteIp(ex), HttpUtil.authTokenId(ex),
                    HttpUtil.queryParameters(ex), Map.of(), "stream_opened");
            Predicate<Config.Rules> authorized = HttpUtil.stillAuthorized(ex, config, permission());
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store, no-transform");
            ex.getResponseHeaders().set("X-Accel-Buffering", "no");
            OutputStream out = HttpUtil.startStream(ex);
            Workers.limitTime(false); // the connection has a limit per write instead
            send(sub, wanted, authorized, out);
        } finally {
            connection.close();
            connection.detachWriter();
            Workers.limitTime(true);
            ex.close();
        }
    }

    /** Writes the replay, {@code ready} and then what happens, until either side ends the stream. */
    private void send(EventLog.Subscription<E> sub, BiPredicate<E, Config.Rules> wanted, Predicate<Config.Rules> authorized, OutputStream out) {
        StreamConnection connection = sub.connection();
        StringBuilder chunk = new StringBuilder(RETRY);
        int replayed = 0;
        for (E e : sub.replay()) {
            Config.Rules rules = config.rules();
            if (!wanted.test(e, rules)) continue;
            chunk.append(frame(e));
            replayed++;
            if (chunk.length() < REPLAY_CHUNK) continue;
            if (!authorized.test(rules) || !write(connection, out, chunk.toString())) return;
            chunk.setLength(0);
        }
        JsonObject ready = Json.obj("epoch", events.epoch(), "seq", sub.seq(), "replayed", replayed, "gap", sub.gap());
        chunk.append("event: ready\ndata: ").append(Json.stringify(ready)).append("\n\n");
        if (!authorized.test(config.rules()) || !write(connection, out, chunk.toString())) return;

        while (connection.isActive()) {
            Object item;
            try {
                item = connection.next(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            Config.Rules rules = config.rules();
            if (!authorized.test(rules)) break; // revoked, rotated, expired or no longer permitted
            if (item == null) continue;
            String text;
            if (StreamConnection.isKeepalive(item)) {
                text = KEEPALIVE;
            } else {
                @SuppressWarnings("unchecked") // this connection only gets what its EventLog publishes
                E event = (E) item;
                if (!wanted.test(event, rules)) continue;
                text = frame(event);
            }
            if (!write(connection, out, text)) break;
        }
    }

    private String frame(E e) {
        return "id: " + events.epoch() + "." + e.seq() + "\nevent: " + e.type() + "\ndata: " + Json.stringify(e.toJson()) + "\n\n";
    }

    private static boolean write(StreamConnection connection, OutputStream out, String chunk) {
        if (!connection.beginWrite()) return false;
        try {
            out.write(chunk.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException clientGone) {
            return false;
        } finally {
            connection.endWrite();
        }
    }

    /** Parses the start point; malformed values are a 400. */
    static EventLog.Resume resume(String lastEventId, String history) throws HttpUtil.BadRequestException {
        if (lastEventId != null && !lastEventId.isBlank()) {
            String id = lastEventId.trim();
            int dot = id.lastIndexOf('.');
            try {
                if (dot <= 0) throw new NumberFormatException();
                return EventLog.Resume.after(id.substring(0, dot), Long.parseLong(id.substring(dot + 1)));
            } catch (NumberFormatException e) {
                throw new HttpUtil.BadRequestException("Last-Event-ID must look like <epoch>.<seq>");
            }
        }
        if (history == null || history.isEmpty()) return EventLog.Resume.history(0);
        if ("all".equals(history)) return EventLog.Resume.history(EventLog.Resume.ALL);
        try {
            int n = Integer.parseInt(history);
            if (n < 0) throw new NumberFormatException();
            return EventLog.Resume.history(n);
        } catch (NumberFormatException e) {
            throw new HttpUtil.BadRequestException("history must be a non-negative number or 'all'");
        }
    }
}
