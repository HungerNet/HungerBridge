package com.hungerbridge.common;

import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.events.TpsWatcher;
import com.hungerbridge.common.http.ApiHandler;
import com.hungerbridge.common.http.HttpUtil;
import com.hungerbridge.common.http.RequestState;
import com.hungerbridge.common.http.v2.AuthCheckHandler;
import com.hungerbridge.common.http.v2.EventsHandler;
import com.hungerbridge.common.http.v2.LogHandler;
import com.hungerbridge.common.http.v2.MetaHandler;
import com.hungerbridge.common.http.v2.NotFoundHandler;
import com.hungerbridge.common.http.v2.PickupHandler;
import com.hungerbridge.common.http.v2.PingHandler;
import com.hungerbridge.common.http.v2.PlayerHandlers;
import com.hungerbridge.common.http.v2.PlayersListHandler;
import com.hungerbridge.common.http.v2.RunHandler;
import com.hungerbridge.common.http.v2.ServerStopHandler;
import com.hungerbridge.common.http.v2.StatusHandler;
import com.hungerbridge.common.http.v2.StreamHandler;
import com.hungerbridge.common.http.v2.SystemHandlers;
import com.hungerbridge.common.http.v2.WorldHandlers;
import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.stream.LogDistributor;
import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The HungerBridge HTTP API (loader independent). Platform modules supply a
 * {@link CommandExecutor} and a stop action.
 */
public final class BridgeServer {

    /** Wire-protocol major version, advertised in {@value #PROTOCOL_HEADER} and /server/meta. */
    public static final int PROTOCOL_VERSION = 2;
    public static final String PROTOCOL_HEADER = "X-HungerBridge-Protocol";

    /**
     * Worker threads. SSE streams hold a thread for their lifetime, so the pool must grow
     * on demand (direct hand-off) instead of queueing behind a few core threads. When all are
     * busy, new requests are refused ({@code AbortPolicy}: the JDK closes the connection).
     * Running them on the calling thread would block the only thread that accepts connections.
     */
    private static final int MAX_WORKERS = 512;

    /**
     * Seconds a client has to send one request, headers and body. The JDK has no limit by
     * default, so half-sent requests would hold every worker for good, also from addresses the
     * IP filter refuses: it can only look at a request that has arrived. With the limit it takes
     * a client that keeps {@link #MAX_WORKERS} of them open all the time; only a firewall (or
     * the default bind address) keeps such a client out.
     */
    private static final String MAX_REQUEST_SECONDS = "10";

    /** How long {@link #stop} waits for the event streams to send their last events. */
    private static final long STREAM_FLUSH_MS = 500L;

    private final Path configDir;
    private final Config config;
    private final Logger logger;
    private final CommandExecutor executor;
    private final Runnable minecraftStopHandler;

    private HttpServer server;
    private ThreadPoolExecutor pool;
    private ScheduledExecutorService auditTimer;
    private ScheduledExecutorService tpsTimer;
    private volatile boolean stopRequested;

    public BridgeServer(Path configDir, Config config, Logger logger, CommandExecutor executor) {
        this(configDir, config, logger, executor, null);
    }

    public BridgeServer(Path configDir, Config config, Logger logger, CommandExecutor executor, Runnable minecraftStopHandler) {
        this.configDir = configDir;
        this.config = config;
        this.logger = logger;
        this.executor = executor;
        this.minecraftStopHandler = minecraftStopHandler;
    }

    /**
     * @throws IllegalStateException when the address can't be used, with a message for the
     *                               server's admin; Minecraft must keep running then
     */
    public synchronized void start() {
        if (server != null) return;

        String bindAddress = config.getBindAddress() != null && !config.getBindAddress().isBlank() ? config.getBindAddress() : "127.0.0.1";
        limitRequestTime();
        try {
            server = HttpServer.create(new InetSocketAddress(bindAddress, config.getPort()), 0);
        } catch (IOException | IllegalArgumentException e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String fix = e instanceof BindException ? "Another program may use the port; every server on a machine needs its own. " : "";
            throw new IllegalStateException("Can't listen on " + bindAddress + ":" + config.getPort() + " (" + reason + "). " + fix
                    + "Change port or bind-address in " + configDir.resolve("config.yaml") + " and restart the server", e);
        }

        AtomicInteger threadIds = new AtomicInteger();
        pool = new ThreadPoolExecutor(4, MAX_WORKERS, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
            Thread t = new Thread(r, "HungerBridge-Http-" + threadIds.incrementAndGet());
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(pool);
        HttpUtil.resetRateLimits();
        AuditLogger.start(logger);

        List<ApiHandler> api = handlers();
        Map<String, List<ApiHandler>> byPath = new LinkedHashMap<>();
        for (ApiHandler h : api) byPath.computeIfAbsent(h.path(), path -> new ArrayList<>()).add(h);
        Map<String, HttpHandler> routes = new LinkedHashMap<>();
        byPath.forEach((path, handlers) -> routes.put(path, ApiHandler.route(handlers)));
        routes.put("/pickup", new PickupHandler(config));
        routes.put("/", new NotFoundHandler(config));

        for (Map.Entry<String, HttpHandler> e : routes.entrySet()) {
            HttpContext context = server.createContext(e.getKey(), e.getValue());
            context.getFilters().add(new RequestStateFilter(config, logger));
            context.getFilters().add(new ProtocolHeaderFilter());
            context.getFilters().add(new RemoteIpFilter(config));
            context.getFilters().add(new AuditFilter(config));
        }

        auditTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HungerBridge-Audit");
            t.setDaemon(true);
            return t;
        });
        auditTimer.scheduleAtFixedRate(AuditLogger::endMinute, 1, 1, TimeUnit.MINUTES);
        server.start();
        tpsTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HungerBridge-TpsWatcher");
            t.setDaemon(true);
            return t;
        });
        TpsWatcher watcher = new TpsWatcher();
        tpsTimer.scheduleWithFixedDelay(() -> watchTps(watcher), TpsWatcher.INTERVAL_SECONDS, TpsWatcher.INTERVAL_SECONDS, TimeUnit.SECONDS);
        if (logger != null) {
            logger.info("HTTP API listening on " + bindAddress + ":" + getPort() + " (protocol v" + PROTOCOL_VERSION + ", " + (api.size() + 1) + " endpoints)");
        }
        warnAboutExposure(server.getAddress());
    }

    /** Every endpoint with a signature; {@code /pickup/{id}} is the only one without. */
    List<ApiHandler> handlers() {
        List<ApiHandler> api = new ArrayList<>();
        api.add(new PingHandler(config, logger));
        api.add(new AuthCheckHandler(config, logger));
        api.add(new RunHandler(config, logger, executor));
        api.add(new ServerStopHandler(config, logger, this::stopMinecraftServer));
        api.add(new LogHandler(config, logger));
        api.add(new MetaHandler(config, logger, this::getPort));
        api.add(new StatusHandler(config, logger, executor));
        api.add(new StreamHandler(config, logger));
        api.add(new EventsHandler(config, logger));
        api.add(new PlayersListHandler(config, logger, executor));
        api.addAll(PlayerHandlers.all(config, logger, executor.players()));
        api.addAll(SystemHandlers.all(config, logger));
        api.addAll(WorldHandlers.all(config, logger, executor));
        return api;
    }

    /**
     * Read once per JVM, when the first {@code HttpServer} is created, and shared with other
     * plugins that use it. A value the administrator set wins.
     */
    private static void limitRequestTime() {
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) {
            System.setProperty("sun.net.httpserver.maxReqTime", MAX_REQUEST_SECONDS);
        }
    }

    private void warnAboutExposure(InetSocketAddress address) {
        if (logger == null || address.getAddress() == null || address.getAddress().isLoopbackAddress()) return;
        logger.warn("The API listens on " + address.getAddress().getHostAddress() + " without encryption: anyone on the network path can read"
                + " command output, the console and the secret of a token while it is picked up. Set bind-address to 127.0.0.1 and put a"
                + " reverse proxy with TLS, a VPN or an SSH tunnel in front of it, and let a firewall admit only the clients you know");
    }

    /** An exception would end the timer. */
    private void watchTps(TpsWatcher watcher) {
        try {
            watcher.sample(executor.performance().tps1m(), config.getTpsAlertThreshold());
        } catch (RuntimeException e) {
            if (logger != null) logger.warn("Could not check the TPS: " + e);
        }
    }

    /** The platform calls this once Minecraft has started. */
    public void minecraftStarted() {
        GameEvents.get().serverStarted(config.getPlatform(), config.getMinecraftVersion());
    }

    /** The platform calls this when Minecraft begins to stop, before {@link #stop}. */
    public void minecraftStopping() {
        GameEvents.get().serverStopping(stopRequested ? "api" : "unknown");
    }

    /** Actual bound port (differs from config when the configured port is 0). */
    public synchronized int getPort() {
        return server != null ? server.getAddress().getPort() : config.getPort();
    }

    public synchronized void stop() {
        if (tpsTimer != null) {
            tpsTimer.shutdownNow();
            tpsTimer = null;
        }
        // Clients should see server_stopping and what came before it.
        GameEvents.get().finish(STREAM_FLUSH_MS);
        LogDistributor.get().close();
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        if (auditTimer != null) {
            auditTimer.shutdownNow();
            auditTimer = null;
            AuditLogger.endMinute();
        }
        try {
            TokenManager tm = config != null ? config.getTokenManager() : null;
            if (tm != null) tm.shutdown();
        } catch (Exception ignored) {
        }
        if (logger != null) logger.info("HTTP API stopped");
    }

    public void stopMinecraftServer() {
        if (minecraftStopHandler != null) {
            stopRequested = true;
            minecraftStopHandler.run();
        }
    }

    /** Binds per-request state to the worker thread (see {@link RequestState}). */
    private static final class RequestStateFilter extends Filter {
        private final Config config;
        private final Logger logger;
        private final AtomicBoolean proxyWarning = new AtomicBoolean();

        private RequestStateFilter(Config config, Logger logger) {
            this.config = config;
            this.logger = logger;
        }

        @Override
        public String description() {
            return "hungerbridge-request-state";
        }

        @Override
        public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
            RequestState.of(exchange).setRemoteIp(HttpUtil.resolveRemoteIp(exchange, config));
            warnAboutProxy(exchange);
            try {
                chain.doFilter(exchange);
            } finally {
                RequestState.clear();
            }
        }

        /** Behind a proxy on this machine every client looks local, and the default IP filter admits them all. */
        private void warnAboutProxy(HttpExchange exchange) {
            if (logger == null || config == null || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                    || IpMatcher.matchesAny(config.getSecurity().trustedProxies(), exchange.getRemoteAddress().getAddress().getHostAddress())
                    || !exchange.getRequestHeaders().containsKey("X-Forwarded-For") && !exchange.getRequestHeaders().containsKey("Forwarded")
                    || !proxyWarning.compareAndSet(false, true)) return;
            String proxy = exchange.getRemoteAddress().getAddress().getHostAddress();
            logger.warn("Requests arrive through a proxy on this machine, so the IP filter and the rate limits treat every client as " + proxy + "."
                    + " Add " + proxy + " to trusted-proxies in security.yaml");
        }
    }

    private static final class ProtocolHeaderFilter extends Filter {
        @Override
        public String description() {
            return "hungerbridge-protocol-header";
        }

        @Override
        public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
            exchange.getResponseHeaders().set(PROTOCOL_HEADER, Integer.toString(PROTOCOL_VERSION));
            chain.doFilter(exchange);
        }
    }

    private static final class RemoteIpFilter extends Filter {
        private final Config config;

        private RemoteIpFilter(Config config) {
            this.config = config;
        }

        @Override
        public String description() {
            return "remote-ip-whitelist";
        }

        @Override
        public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
            if (config == null || !config.isRemoteAllowed(HttpUtil.remoteIp(exchange))) {
                AuditLogger.logRejected(config != null ? config.getConfigDir() : null, exchange.getRequestURI().getRawPath(), exchange.getRequestMethod(),
                        HttpUtil.remoteIp(exchange), exchange.getRequestHeaders().getFirst("X-Auth-Id"), "ip_not_allowed");
                HttpUtil.error(exchange, 403, "forbidden", "Remote IP not allowed by policy", config, "ip_not_allowed");
                return;
            }
            chain.doFilter(exchange);
        }
    }

    private static final class AuditFilter extends Filter {
        private final Config config;

        private AuditFilter(Config config) {
            this.config = config;
        }

        @Override
        public String description() {
            return "hungerbridge-audit";
        }

        @Override
        public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
            Path dir = config != null ? config.getConfigDir() : null;
            String path = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            String remoteIp = HttpUtil.remoteIp(exchange);
            String claimedId = exchange.getRequestHeaders().getFirst("X-Auth-Id");
            String result = "exception";
            try {
                chain.doFilter(exchange);
                result = exchange.getResponseCode() >= 400 ? "failure:" + exchange.getResponseCode() : "success";
            } finally {
                String tokenId = RequestState.of(exchange).tokenId();
                if (tokenId == null && exchange.getResponseCode() == 429) {
                    AuditLogger.logRejected(dir, path, method, remoteIp, claimedId, "rate_limited");
                } else if (tokenId == null) {
                    AuditLogger.logUnauthenticated(dir, path, method, remoteIp, claimedId, result);
                } else {
                    Map<String, String> params = new LinkedHashMap<>();
                    String query = exchange.getRequestURI().getRawQuery();
                    if (query != null && !query.isBlank()) {
                        for (String pair : query.split("&", 32)) {
                            String[] kv = pair.split("=", 2);
                            params.put(kv[0], kv.length > 1 ? kv[1] : "");
                        }
                    }
                    com.google.gson.JsonObject json = RequestState.of(exchange).json();
                    if (json != null) {
                        for (var entry : json.entrySet()) {
                            params.put(entry.getKey(), entry.getValue().isJsonPrimitive() ? entry.getValue().getAsString() : entry.getValue().toString());
                        }
                    }
                    AuditLogger.logRequest(dir, path, method, remoteIp, tokenId, params, result);
                }
            }
        }
    }

    public Logger getLogger() {
        return logger;
    }

    public Config getConfig() {
        return config;
    }

    public synchronized boolean reloadConfig() {
        try {
            boolean ok = config.reload(logger);
            HttpUtil.resetRateLimits();
            return ok;
        } catch (Exception e) {
            if (logger != null) logger.warn("Failed to reload config: " + e.getMessage());
            return false;
        }
    }
}
