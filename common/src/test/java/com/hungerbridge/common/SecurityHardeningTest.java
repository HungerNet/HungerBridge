package com.hungerbridge.common;

import com.hungerbridge.common.log.MessageNormalizer;
import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.security.TokenManager.VerifyResult;
import com.hungerbridge.common.stream.LogDistributor;
import com.hungerbridge.common.stream.StreamConnection;
import com.hungerbridge.common.testing.FakeExecutor;
import com.hungerbridge.common.testing.SignedHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Regression tests for the security audit fixed in 5-alpha.7. */
public final class SecurityHardeningTest {

    private static final String LIMITS = "rate-limits:\n  per-ip: {burst: 5000, rps: 5000}\n  per-token: {burst: 5000, rps: 5000}\n  pickup: {burst: 5000, rps: 5000}\n";
    private static final String POLICIES = "policies:\n  - id: admin\n    permissions: [\"*\"]\n  - id: moderator\n    permissions: [\"server.ping\"]\n  - id: none\n    permissions: []\n";

    private Path dir;
    private Config config;
    private TokenManager tm;
    private BridgeServer server;
    private String base;
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final Logger logger = entry -> logged.add(entry.level() + "|" + entry.message());

    private void start(String securityYaml, String policiesYaml) throws Exception {
        dir = Files.createTempDirectory("hb-sec");
        Files.writeString(dir.resolve("config.yaml"), "port: 0\nbind-address: 127.0.0.1\n");
        Files.writeString(dir.resolve("security.yaml"), securityYaml);
        Files.writeString(dir.resolve("policies.yaml"), policiesYaml);
        config = Config.load(dir, logger);
        tm = new TokenManager(dir, logger);
        config.setTokenManager(tm);
        server = new BridgeServer(dir, config, logger, new FakeExecutor(line -> {}), () -> {});
        server.start();
        base = "http://127.0.0.1:" + server.getPort();
    }

    private SignedHttp token(String id, String policy) {
        TokenManager.IssueResult r = tm.issueTokenWithPickup(id, 0L, null, 300);
        tm.setTokenPolicyId(r.tokenId, policy);
        return new SignedHttp(base, r.tokenId, tm.consumePickup(r.pickupId, r.passkey).secret);
    }

    private static String sign(TokenManager tokens, String text) {
        TokenManager.Token t = tokens.listTokens().get("a");
        return TokenManager.hmacHex(tokens.deriveTokenKey(t.id, t.salt), text);
    }

    /** Sends {@code request} from {@code source} and returns what arrives until the server closes or the timeout. */
    private String raw(String source, String request, int timeoutMillis) throws Exception {
        java.io.ByteArrayOutputStream answer = new java.io.ByteArrayOutputStream();
        try (Socket s = new Socket()) {
            s.bind(new InetSocketAddress(InetAddress.getByName(source), 0));
            s.connect(new InetSocketAddress("127.0.0.1", server.getPort()));
            s.setSoTimeout(timeoutMillis);
            s.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            s.getInputStream().transferTo(answer);
        } catch (java.net.SocketException | java.net.SocketTimeoutException e) {
            // what arrived so far
        }
        return answer.toString(StandardCharsets.UTF_8);
    }

    private InputStream openStream(SignedHttp client) throws Exception {
        SignedHttp.Signed s = client.sign("GET", "/server/stream", "");
        return client.client().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/server/stream"))
                .header("X-Auth-Id", s.tokenId).header("X-Auth-Timestamp", s.timestamp).header("X-Auth-Nonce", s.nonce)
                .header("X-Auth-Signature", s.signature).build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream()).body();
    }

    private static String get(String target, String... headers) {
        return "GET " + target + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" + String.join("", Stream.of(headers).map(h -> h + "\r\n").toList()) + "\r\n";
    }

    private String audit() throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> files = Files.list(dir.resolve("logs"))) {
            for (Path f : files.toList()) sb.append(Files.readString(f));
        }
        return sb.toString();
    }

    private static void eventually(java.util.concurrent.Callable<Boolean> condition, String message) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (condition.call()) return;
            Thread.sleep(50);
        }
        fail(message);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop();
        assertEquals(0, LogDistributor.get().clientCount(), "a stream kept its slot");
    }

    // --- policies -----------------------------------------------------------------------

    @Test
    public void thereIsNoHiddenPolicy() throws Exception {
        start(LIMITS, "policies:\n  - id: other\n    permissions: [\"server.ping\"]\n");
        SignedHttp moderator = token("m", "moderator");
        assertEquals(403, moderator.get("/ping").status);
        assertEquals(403, moderator.post("/server/run", "{\"command\":\"list\"}").status);
    }

    @Test
    public void anInvalidFileOnReloadChangesNothing() throws Exception {
        start(LIMITS, POLICIES);
        SignedHttp moderator = token("m", "moderator");
        for (String broken : List.of("policies:\n  - id: [", "policies: nope\n", "just text", "")) {
            Files.writeString(dir.resolve("policies.yaml"), broken);
            Files.writeString(dir.resolve("security.yaml"), LIMITS + "skew-seconds: 7\n");
            assertFalse(config.reload(logger), broken);
            assertEquals(200, moderator.get("/ping").status);
            assertEquals(403, moderator.post("/server/run", "{\"command\":\"list\"}").status);
            assertEquals(300L, config.getSecurity().skewSeconds(), "no file may be applied when another one is invalid");
        }
        Files.writeString(dir.resolve("policies.yaml"), POLICIES);
        assertTrue(config.reload(logger));
        assertEquals(7L, config.getSecurity().skewSeconds());
    }

    @Test
    public void invalidFilesAtStartupGrantNothing() throws Exception {
        start("ips: [\n", "policies:\n  - id: [");
        assertTrue(config.getTokensConfig().policies.isEmpty());
        assertTrue(config.isRemoteAllowed("127.0.0.1"));
        assertFalse(config.isRemoteAllowed("10.0.0.1"));
        assertEquals(403, token("m", "admin").get("/ping").status);
    }

    @Test
    public void anInvalidDefaultExpiryIsNotForever() throws Exception {
        start(LIMITS, "policies:\n  - id: temp\n    default-expiry: 30d\n    permissions: [\"server.ping\"]\n");
        assertEquals(TokensConfig.TokenPolicy.INVALID_EXPIRY, config.getTokensConfig().getPolicy("temp").defaultExpiry);
        CommonCommandHandler.handle(server, new String[] {"token", "create", "a", "temp"});
        assertNull(tm.listTokens().get("a"));
        CommonCommandHandler.handle(server, new String[] {"token", "create", "a", "temp", String.valueOf(Long.MAX_VALUE)});
        assertNull(tm.listTokens().get("a"), "an overflowing expiry must not become 'never'");
        CommonCommandHandler.handle(server, new String[] {"token", "create", "a", "temp", "60"});
        assertTrue(tm.listTokens().get("a").expiry > 0L);
    }

    // --- tokens -------------------------------------------------------------------------

    @Test
    public void rotatingNeverRevivesAToken() throws Exception {
        TokenManager tokens = new TokenManager(Files.createTempDirectory("hb-rot"), null);
        TokenManager.Token t = tokens.createToken("a", List.of(), 60L);
        long expiry = t.expiry;
        assertNotNull(tokens.rotateToken("a"));
        assertEquals(expiry, tokens.listTokens().get("a").expiry, "the expiry stays");
        t.expiry = Instant.now().getEpochSecond() - 5;
        assertNull(tokens.rotateToken("a"));
        assertTrue(tokens.listTokens().get("a").expiry > 0L);
    }

    @Test
    public void aChangeThatWasNotSavedIsReported() throws Exception {
        Path d = Files.createTempDirectory("hb-ro");
        TokenManager tokens = new TokenManager(d, null);
        tokens.createToken("a", List.of());
        Path file = d.resolve("storage/tokens.json");
        Files.delete(file);
        Files.createDirectories(file.resolve("blocked")); // a directory that isn't empty can't be replaced
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> tokens.revokeToken("a"));
        assertTrue(e.getMessage().contains("NOT saved"), e.getMessage());
        assertTrue(tokens.listTokens().get("a").revoked, "revoked for this run at least");
        assertThrows(IllegalStateException.class, () -> tokens.createToken("b", List.of()));
        assertNull(tokens.listTokens().get("b"));
    }

    @Test
    public void storageIsPrivateAndADamagedMasterKeyIsRefused() throws Exception {
        Path d = Files.createTempDirectory("hb-perm");
        if (!Files.getFileStore(d).supportsFileAttributeView("posix")) return;
        TokenManager tokens = new TokenManager(d, null);
        tokens.issueTokenWithPickup("a", 0L, null, 300);
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(d.resolve("storage"))));
        try (Stream<Path> files = Files.list(d.resolve("storage"))) {
            for (Path f : files.toList()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)), f.toString());
        }
        Files.write(d.resolve("storage/master.key"), new byte[3]);
        assertThrows(RuntimeException.class, () -> new TokenManager(d, null));
    }

    @Test
    public void noncesSurviveARestartAndAreStoredOnlyForUsableTokens() throws Exception {
        Path d = Files.createTempDirectory("hb-nonce");
        TokenManager tokens = new TokenManager(d, null);
        TokenManager.Token t = tokens.createToken("a", List.of());
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = sign(tokens, TokenManager.canonicalRequest("GET", "/ping", ts, "n1", ""));
        assertEquals(VerifyResult.OK, tokens.verifyHmacDetailed("a", ts, "n1", sig, "GET", "/ping", "", 0L));
        TokenManager restarted = new TokenManager(d, null);
        assertEquals(VerifyResult.NONCE_REPLAY, restarted.verifyHmacDetailed("a", ts, "n1", sig, "GET", "/ping", "", 0L));

        String sig2 = sign(tokens, TokenManager.canonicalRequest("GET", "/ping", ts, "n2", ""));
        t.revoked = true;
        assertEquals(VerifyResult.REVOKED, tokens.verifyHmacDetailed("a", ts, "n2", sig2, "GET", "/ping", "", 0L));
        t.revoked = false;
        assertEquals(VerifyResult.OK, tokens.verifyHmacDetailed("a", ts, "n2", sig2, "GET", "/ping", "", 0L), "a refused request stores nothing");

        String big = "x".repeat(TokenManager.MAX_NONCE_LENGTH + 1);
        String sig3 = sign(tokens, TokenManager.canonicalRequest("GET", "/ping", ts, big, ""));
        assertNotEquals(VerifyResult.OK, tokens.verifyHmacDetailed("a", ts, big, sig3, "GET", "/ping", "", 0L));
    }

    @Test
    public void reloadAppliesTheClockWindowWithoutReopeningOldNonces() throws Exception {
        start(LIMITS + "skew-seconds: 5\n", POLICIES);
        SignedHttp admin = token("a", "admin");
        long old = Instant.now().getEpochSecond() - 100;
        assertEquals(401, admin.send("GET", "/ping", null, admin.sign("GET", "/ping", "", old, null)).status);
        assertEquals(200, admin.get("/ping").status);
        Files.writeString(dir.resolve("security.yaml"), LIMITS + "skew-seconds: 300\n");
        assertTrue(config.reload(logger));
        assertEquals(401, admin.send("GET", "/ping", null, admin.sign("GET", "/ping", "", old, null)).status,
                "its nonce may have been forgotten under the shorter window");
        assertEquals(200, admin.get("/ping").status);
        Files.writeString(dir.resolve("security.yaml"), LIMITS + "skew-seconds: 5\n");
        assertTrue(config.reload(logger));
        assertEquals(401, admin.send("GET", "/ping", null, admin.sign("GET", "/ping", "", Instant.now().getEpochSecond() - 20, null)).status);
    }

    // --- requests -----------------------------------------------------------------------

    @Test
    public void aSignedQueryCannotBeChanged() throws Exception {
        assertEquals("", TokenManager.canonicalQuery(null));
        assertEquals("b=x%20y&history=50", TokenManager.canonicalQuery("history=50&b=x%20y"));
        assertEquals("a=1&a=2&c=&d=%2B%3D%C3%A9~", TokenManager.canonicalQuery("d=+=%c3%a9%7E&c&a=2&&a=1"));
        assertThrows(IllegalArgumentException.class, () -> TokenManager.canonicalQuery("a=%zz"));

        start(LIMITS, POLICIES);
        token("a", "admin");
        for (int min : new int[] {1, 2}) {
            Files.writeString(dir.resolve("security.yaml"), LIMITS + "min-auth-version: " + min + "\n");
            assertTrue(config.reload(logger));
            assertTrue(v2("/ping?x=1&a=b", "a=b&x=1", "2").startsWith("HTTP/1.1 200"));
            assertTrue(v2("/ping?x=2&a=b", "a=b&x=1", "2").contains("invalid_credentials"));
            assertTrue(v2("/ping", "", "3").contains("auth_version_unsupported"));
            String v1 = v2("/ping", null, null);
            assertTrue(min == 1 ? v1.startsWith("HTTP/1.1 200") : v1.contains("auth_version_too_old"), v1);
            // Version 1 can't protect a query, so it must not have one.
            for (String version : new String[] {null, "1"}) {
                String unsigned = v2("/ping?x=1", null, version);
                assertTrue(unsigned.contains(min == 1 ? "query_not_signed" : "auth_version_too_old"), unsigned);
                assertTrue(unsigned.startsWith("HTTP/1.1 401"), unsigned);
            }
        }
    }

    private String v2(String target, String signedQuery, String version) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = java.util.UUID.randomUUID().toString();
        String signature = sign(tm, "GET\n/ping\n" + (signedQuery == null ? "" : signedQuery + "\n") + ts + "\n" + nonce + "\n");
        List<String> headers = new ArrayList<>(List.of("X-Auth-Id: a", "X-Auth-Timestamp: " + ts, "X-Auth-Nonce: " + nonce, "X-Auth-Signature: " + signature));
        if (version != null) headers.add("X-Auth-Version: " + version);
        return raw("127.0.0.1", get(target, headers.toArray(String[]::new)), 5000);
    }

    @Test
    public void encodedPathsAreNotAliases() throws Exception {
        start(LIMITS, POLICIES);
        for (String path : List.of("/ping%3Fzz", "/ping%23a", "/ping%20", "/%70ing")) {
            assertTrue(raw("127.0.0.1", get(path), 5000).startsWith("HTTP/1.1 404"), path);
        }
        assertTrue(raw("127.0.0.1", get("/ping/"), 5000).startsWith("HTTP/1.1 401"));
    }

    @Test
    public void aBodyWithoutCredentialsIsNotRead() throws Exception {
        start(LIMITS, POLICIES);
        String answer = raw("127.0.0.1", "POST /server/run HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-Length: 1000000\r\n\r\n{\"command\":\"top\"", 1500);
        assertTrue(answer.startsWith("HTTP/1.1 401"), answer);
        eventually(() -> Files.exists(dir.resolve("logs")), "audited");
        assertFalse(audit().contains("top"));
    }

    @Test
    public void nobodyCanUseUpAnotherTokensRequests() throws Exception {
        start("rate-limits:\n  per-ip: {burst: 5000, rps: 5000}\n  per-token: {burst: 3, rps: 1}\n", POLICIES);
        SignedHttp victim = token("victim", "admin");
        SignedHttp attacker = new SignedHttp(base, "victim", "00".repeat(32));
        for (int i = 0; i < 20; i++) assertEquals(401, attacker.send("GET", "/ping", null, attacker.sign("GET", "/ping", "")).status);
        for (int i = 0; i < 3; i++) assertEquals(200, victim.get("/ping").status);
    }

    @Test
    public void unknownPathsAndWrongMethodsAreRateLimited() throws Exception {
        start("rate-limits:\n  per-ip: {burst: 4, rps: 1}\n", POLICIES);
        for (String request : List.of(get("/nope"), get("/server/run"), get("/pickup/x"), get("/ping"))) {
            assertFalse(raw("127.0.0.1", request, 5000).startsWith("HTTP/1.1 429"));
        }
        assertTrue(raw("127.0.0.1", get("/nope"), 5000).startsWith("HTTP/1.1 429"));
    }

    @Test
    public void thePasskeyCanBeAHeader() throws Exception {
        start(LIMITS, POLICIES);
        TokenManager.IssueResult r = tm.issueTokenWithPickup("p", 0L, null, 300);
        assertTrue(raw("127.0.0.1", get("/pickup/" + r.pickupId, "X-Pickup-Passkey: wrong"), 5000).startsWith("HTTP/1.1 4"));
        assertTrue(raw("127.0.0.1", get("/pickup/" + r.pickupId, "X-Pickup-Passkey: " + r.passkey), 5000).contains("token_secret"));
        assertFalse(audit().contains(r.passkey));
    }

    @Test
    public void onlyATrustedProxyNamesTheClient() throws Exception {
        String ips = "ips:\n  mode: whitelist\n  list: [127.0.0.1, 203.0.113.7]\n";
        start(LIMITS + ips, POLICIES);
        assertTrue(raw("127.0.0.2", get("/ping", "X-Forwarded-For: 203.0.113.7"), 5000).startsWith("HTTP/1.1 403"), "untrusted peer");
        assertTrue(raw("127.0.0.1", get("/ping", "X-Forwarded-For: 198.51.100.1"), 5000).startsWith("HTTP/1.1 401"));
        assertTrue(logged.stream().anyMatch(l -> l.contains("trusted-proxies")), logged.toString());

        Files.writeString(dir.resolve("security.yaml"), LIMITS + ips + "trusted-proxies: [127.0.0.1, 10.0.0.0/8]\n");
        assertTrue(config.reload(logger));
        assertTrue(raw("127.0.0.1", get("/ping", "X-Forwarded-For: 203.0.113.7"), 5000).startsWith("HTTP/1.1 401"));
        assertTrue(raw("127.0.0.1", get("/ping", "X-Forwarded-For: 203.0.113.7:4711, 10.1.2.3"), 5000).startsWith("HTTP/1.1 401"));
        assertTrue(raw("127.0.0.1", get("/ping", "X-Forwarded-For: 203.0.113.7, 198.51.100.1"), 5000).startsWith("HTTP/1.1 403"), "spoofed left part");
        assertTrue(raw("127.0.0.1", get("/ping", "X-Forwarded-For: localhost"), 5000).startsWith("HTTP/1.1 403"));
        assertTrue(audit().contains("remote_ip=198.51.100.1"));
    }

    @Test
    public void halfSentRequestsDoNotBlockTheServer() throws Exception {
        start(LIMITS, POLICIES);
        assertNotNull(System.getProperty("sun.net.httpserver.maxReqTime"));
        SignedHttp admin = token("a", "admin");
        List<Socket> open = new ArrayList<>();
        try {
            for (int i = 0; i < 140; i++) {
                Socket s = new Socket("127.0.0.1", server.getPort());
                s.getOutputStream().write("GET /ping HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII));
                open.add(s);
            }
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(200, admin.get("/ping").status));
        } finally {
            for (Socket s : open) s.close();
        }
    }

    // --- audit log ----------------------------------------------------------------------

    @Test
    public void auditEntriesCannotBeForgedOrHidden() throws Exception {
        start(LIMITS, POLICIES);
        SignedHttp admin = token("a", "admin");
        assertEquals(200, admin.post("/server/run", "{\"command\":\"give Steve cookie 1 token=abc x\\n2020 fake\"}").status);
        raw("127.0.0.1", get("/nope%0Afake?a=%0Ab&c=d", "X-Auth-Id: admin result=success"), 5000);
        raw("127.0.0.2", get("/ping"), 5000);
        eventually(() -> audit().contains("ip_not_allowed"), "denied requests are audited");
        String log = audit();
        assertTrue(log.contains("give Steve cookie 1 token=[REDACTED] x\\u000a2020 fake"), log);
        assertFalse(log.contains("abc"), log);
        assertTrue(log.contains("token_id=- claimed_id=\"admin result=success\""), log);
        assertTrue(log.lines().allMatch(l -> l.matches("\\d{4}-\\d\\d-\\d\\dT\\S+Z method=.* result=\\S+")), log);
    }

    @Test
    public void rejectedRequestsDoNotFillTheAuditLog() throws Exception {
        start(LIMITS, POLICIES);
        for (int i = 0; i < 50; i++) raw("127.0.0.2", get("/ping"), 5000);
        assertEquals(1, audit().lines().filter(l -> l.contains("ip_not_allowed")).count());
        String huge = "x".repeat(50_000);
        raw("127.0.0.1", get("/ping?q=" + huge, "X-Auth-Id: " + huge), 5000);
        assertTrue(audit().length() < 3000, "values are cut: " + audit().length());
    }

    /** Every request without valid credentials is either listed or counted in {@code unlisted_requests}. */
    private void allAccountedFor(long requests) throws Exception {
        eventually(() -> { // an entry is written just after its response
            AuditLogger.endMinute();
            return unauthenticatedInAudit() == requests;
        }, "audit entries for all " + requests + " requests");
    }

    private long unauthenticatedInAudit() throws Exception {
        return audit().lines().filter(l -> l.contains(" token_id=- ")).mapToLong(l -> {
            var unlisted = java.util.regex.Pattern.compile(" unlisted_requests=(\\d+) ").matcher(l);
            return unlisted.find() ? Long.parseLong(unlisted.group(1)) : 1L;
        }).sum();
    }

    @Test
    public void unauthenticatedRequestsCannotSilenceTheAuditLog() throws Exception {
        // Regression: they shared 20 MiB a day. Whoever used that up went unnoticed until midnight UTC.
        start(LIMITS, POLICIES);
        String junk = "/server/run?" + "a=%22&".repeat(500);
        for (int i = 0; i < 300; i++) raw("127.0.0.1", get(junk, "X-Auth-Id: " + "\"".repeat(4000)), 5000);
        AuditLogger.endMinute();
        long flooded = audit().length();
        assertTrue(flooded < 5000, "bounded: " + flooded);
        assertTrue(audit().lines().anyMatch(l -> l.matches("\\S+Z remote_ip=127\\.0\\.0\\.1 token_id=- unlisted_requests=29\\d result=failure:405")), audit());

        raw("127.0.0.1", get("/after-the-flood"), 5000);
        eventually(() -> audit().contains("endpoint=/after-the-flood"), "the next minute lists requests again");
        allAccountedFor(301);
    }

    @Test
    public void manyAddressesCannotHideEachOther() throws Exception {
        start(LIMITS, POLICIES);
        for (int i = 1; i <= 120; i++) for (int j = 0; j < 2; j++) raw("127.0.1." + i, get("/ping"), 5000);
        allAccountedFor(240);
        String log = audit();
        assertTrue(log.contains(" remote_ip=127.0.1.1 token_id=- unlisted_requests=1 result=ip_not_allowed"), log);
        assertTrue(log.contains(" remote_ip=other token_id=- unlisted_requests="), log);
        assertTrue(log.length() < 16_000, "bounded: " + log.length());
    }

    @Test
    public void aPickupIsAlwaysAudited() throws Exception {
        // Regression: it counted as unauthenticated, so a flood hid who redeemed a leaked link.
        start(LIMITS, POLICIES);
        TokenManager.IssueResult r = tm.issueTokenWithPickup("leaked", 0L, null, 300);
        for (int i = 0; i < 120; i++) raw("127.0.0.1", get("/pickup/" + i + "?passkey=x"), 5000);
        assertTrue(raw("127.0.0.1", get("/pickup/" + r.pickupId + "?passkey=" + r.passkey), 5000).contains("token_secret"));
        eventually(() -> audit().lines().anyMatch(l -> l.contains("endpoint=/pickup/" + r.pickupId) && l.contains(" token_id=leaked ") && l.endsWith("result=success")),
                "audited with its token");
        assertFalse(audit().contains(r.passkey));
    }

    @Test
    public void anIpv6NetworkIsOneClient() {
        assertEquals("192.0.2.1", IpMatcher.client("192.0.2.1"));
        assertEquals("192.0.2.1", IpMatcher.client("::ffff:192.0.2.1"));
        assertEquals("2001:db8:0:1:0:0:0:0/64", IpMatcher.client("2001:db8:0:1::1"));
        assertEquals(IpMatcher.client("2001:db8:0:1::1"), IpMatcher.client("2001:db8:0:1:ffff::2"));
        assertNotEquals(IpMatcher.client("2001:db8:0:1::1"), IpMatcher.client("2001:db8:0:2::1"));
        assertEquals("unknown", IpMatcher.client("example.com"));
    }

    // --- streams and log ----------------------------------------------------------------

    @Test
    public void aStreamEndsWithItsAuthorization() throws Exception {
        start(LIMITS, POLICIES);
        for (String how : List.of("revoke", "rotate", "policy", "expire")) {
            SignedHttp admin = token(how, "admin");
            try (InputStream in = openStream(admin)) {
                eventually(() -> LogDistributor.get().clientCount() == 1, "connected");
                assertTrue(audit().contains("token_id=" + how) && audit().contains("result=stream_opened"));
                switch (how) {
                    case "revoke" -> tm.revokeToken(how);
                    case "rotate" -> tm.rotateToken(how);
                    case "policy" -> tm.setTokenPolicyId(how, "moderator");
                    default -> tm.listTokens().get(how).expiry = 1L;
                }
                LogDistributor.get().publish(0L, "INFO", "t", "l", "secret-after-" + how, null);
                assertFalse(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains("secret-after-" + how));
            }
        }
    }

    @Test
    public void aClientThatStopsReadingLosesItsConnection() throws Exception {
        start(LIMITS, POLICIES);
        SignedHttp admin = token("slow", "admin");
        SignedHttp.Signed s = admin.sign("GET", "/server/stream", "");
        try (Socket socket = new Socket()) {
            socket.setReceiveBufferSize(4096);
            socket.connect(new InetSocketAddress("127.0.0.1", server.getPort()));
            OutputStream out = socket.getOutputStream();
            out.write(get("/server/stream", "X-Auth-Id: slow", "X-Auth-Timestamp: " + s.timestamp, "X-Auth-Nonce: " + s.nonce, "X-Auth-Signature: " + s.signature)
                    .getBytes(StandardCharsets.US_ASCII));
            eventually(() -> LogDistributor.get().clientCount() == 1, "connected");
            for (int i = 0; i < 2000; i++) LogDistributor.get().publish(0L, "INFO", "t", "l", "x".repeat(20_000), null);
            eventually(() -> LogDistributor.get().clientCount() == 0, "the overflowed stream is gone, writer included");
        }
    }

    @Test
    public void streamsAreLimitedPerTokenAndCountUntilTheirWriterIsGone() throws Exception {
        LogDistributor d = LogDistributor.get();
        List<StreamConnection> all = new ArrayList<>();
        for (int i = 0; i < LogDistributor.MAX_CLIENTS_PER_OWNER; i++) all.add(d.subscribe(LogDistributor.Resume.history(0), "a").connection());
        assertThrows(LogDistributor.TooManyClientsException.class, () -> d.subscribe(LogDistributor.Resume.history(0), "a"));
        all.add(d.subscribe(LogDistributor.Resume.history(0), "b").connection());
        StreamConnection first = all.get(0);
        first.attachWriter();
        first.close();
        assertThrows(LogDistributor.TooManyClientsException.class, () -> d.subscribe(LogDistributor.Resume.history(0), "a"));
        first.detachWriter();
        all.add(d.subscribe(LogDistributor.Resume.history(0), "a").connection());
        all.forEach(StreamConnection::close);
    }

    @Test
    public void theEventBufferHasAMemoryLimit() throws Exception {
        LogDistributor d = LogDistributor.get();
        for (int i = 0; i < 400; i++) d.publish(0L, "INFO", "t", "l", "y".repeat(1_000_000), null);
        LogDistributor.Subscription sub = d.subscribe(LogDistributor.Resume.history(Integer.MAX_VALUE));
        sub.connection().close();
        long chars = sub.replay().stream().mapToLong(e -> e.message().length() + e.line().length()).sum();
        assertTrue(chars > 1_000_000 && chars <= LogDistributor.MAX_RING_CHARS, "characters: " + chars);
        assertTrue(sub.replay().get(0).message().contains("more characters]"));
    }

    @Test
    public void escapedControlCharactersDoNotReachTheConsole() throws Exception {
        assertEquals("a[31mb", MessageNormalizer.normalize("{\"text\":\"a\\u0007\\u001b\\u001b[0m[31mb\\r\"}", "26.3"));
        assertEquals("\u001b[2J".substring(1), MessageNormalizer.normalize("[\"\\u001b\",\"\\u001b[0m\",\"[2J\"]", "26.3").strip());
        start(LIMITS, POLICIES);
        SignedHttp admin = token("a", "admin");
        SignedHttp.Result r = admin.post("/server/log", "{\"message\":\"{\\\"text\\\":\\\"x\\\\u001b]0;t\\\\u0007y\\\"}\",\"normalize\":true}");
        assertTrue(r.status == 400 || r.json().get("message").getAsString().chars().noneMatch(Character::isISOControl), r.body);
        assertEquals(400, admin.post("/server/log", "{\"message\":\"" + "x".repeat(40_000) + "\"}").status);
    }

    @Test
    public void normalizingIsLinear() {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertEquals("end", MessageNormalizer.normalize("[CHAT] ".repeat(150_000) + "end", "26.3")));
    }
}
