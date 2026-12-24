package com.hungerbridge.common;

import com.google.gson.JsonObject;
import com.hungerbridge.common.http.Workers;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.security.IpMatcher;
import com.hungerbridge.common.security.RateLimits;
import com.hungerbridge.common.security.RequestSigning;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.stream.LogDistributor;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Regression tests for the edge cases found in the security review of 5-alpha.10. */
public final class SecurityEdgeCasesTest {

    private static final String ADMIN = "- id: admin\n  permissions: [\"*\"]\n";
    private static final PlayerId STEVE = new PlayerId("Steve", PlayerQuery.offlineUuid("Steve"));
    private static final PlayerId ALEX = new PlayerId("Alex", PlayerQuery.offlineUuid("Alex"));
    /** Credentials that anybody can make up. */
    private static final String JUNK = "X-Auth-Id: a\r\nX-Auth-Timestamp: 1\r\nX-Auth-Nonce: n\r\nX-Auth-Signature: 00\r\n";

    private static String get(String target, String headers) {
        return "GET " + target + " HTTP/1.1\r\nHost: x\r\n" + headers + "\r\n";
    }

    private static Socket connect(TestBridge bridge) throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(4096);
        socket.connect(new InetSocketAddress("127.0.0.1", bridge.server.getPort()));
        return socket;
    }

    /** What the server answers until it closes the connection. */
    private static String raw(TestBridge bridge, String request) throws IOException {
        try (Socket socket = connect(bridge)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.replaceFirst("\r\n", "\r\nConnection: close\r\n").getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static SignedHttp.Signed resend(SignedHttp client, String path) {
        return client.sign("GET", path, "");
    }

    /** A signed GET with a query string. */
    private static HttpResponse<String> query(SignedHttp client, String pathAndQuery) throws Exception {
        return client.client().send(client.signedGet(pathAndQuery).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> audit(TestBridge bridge) throws IOException {
        List<String> lines = new ArrayList<>();
        if (!Files.exists(bridge.dir.resolve("logs"))) return lines;
        try (Stream<Path> files = Files.list(bridge.dir.resolve("logs"))) {
            for (Path file : files.toList()) lines.addAll(Files.readAllLines(file));
        }
        return lines;
    }

    private static void eventually(Callable<Boolean> condition, Callable<Object> state) throws Exception {
        for (int i = 0; i < 200; i++) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail(String.valueOf(state.call()));
    }

    /** An entry is written just after its response. */
    private static void audited(TestBridge bridge, String... parts) throws Exception {
        eventually(() -> audit(bridge).stream().anyMatch(line -> Stream.of(parts).allMatch(line::contains)), () -> String.join(" + ", parts) + " in\n" + String.join("\n", audit(bridge)));
    }

    private static Workers workers(TestBridge bridge) throws ReflectiveOperationException {
        Field f = BridgeServer.class.getDeclaredField("workers");
        f.setAccessible(true);
        return (Workers) f.get(bridge.server);
    }

    /** What the server's timer does, as if that many seconds had passed. */
    private static void endStuckRequests(TestBridge bridge, long later) throws ReflectiveOperationException {
        Method m = Workers.class.getDeclaredMethod("endStuckRequests", long.class);
        m.setAccessible(true);
        m.invoke(workers(bridge), System.nanoTime() + TimeUnit.SECONDS.toNanos(later));
    }

    // --- without credentials --------------------------------------------------------------

    @Test
    public void brokenConnectionsDoNotReachTheConsole() throws Exception {
        // Regression: each of them was an error in the server's console and log.
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            String half = "POST /server/run HTTP/1.1\r\nHost: x\r\n" + JUNK + "Content-Length: 100\r\n\r\n{\"command\"";
            for (int i = 0; i < 40; i++) {
                for (String request : List.of(get("/ping", JUNK), half)) {
                    try (Socket socket = connect(bridge)) {
                        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                        socket.setSoLinger(true, 0); // closing it is a reset
                    }
                }
            }
            eventually(() -> workers(bridge).getCompletedTaskCount() >= 80, () -> workers(bridge));
            String invalidChunk = raw(bridge, "POST /server/run HTTP/1.1\r\nHost: x\r\n" + JUNK + "Transfer-Encoding: chunked\r\n\r\nzz\r\n");
            assertTrue(invalidChunk.startsWith("HTTP/1.1 400"), invalidChunk);
            assertEquals(List.of(), bridge.logged.stream().filter(l -> l.contains("error")).toList());

            bridge.executor.performance = null; // a mistake in the bridge still has to show up
            assertEquals(500, bridge.client("admin").get("/world/tps").status);
            assertTrue(bridge.logged.stream().anyMatch(l -> l.startsWith("Unhandled error in /world/tps: java.lang.NullPointerException")), bridge.logged.toString());
        }
    }

    @Test
    public void aClientThatNeverReadsLosesItsConnection() throws Exception {
        // Regression: it kept its thread until it hung up itself, so a few hundred of them were enough to stop the API.
        try (TestBridge bridge = new TestBridge(ADMIN); Socket socket = connect(bridge)) {
            byte[] requests = get("/" + "x".repeat(190), "").repeat(100).getBytes(StandardCharsets.US_ASCII);
            Thread sender = new Thread(() -> {
                try {
                    while (true) socket.getOutputStream().write(requests);
                } catch (IOException e) {
                    // the server closed the connection
                }
            });
            sender.start();
            long[] done = {-1L};
            eventually(() -> { // no request gets answered any more
                long before = done[0];
                done[0] = workers(bridge).getCompletedTaskCount();
                Thread.sleep(100);
                return done[0] == before && workers(bridge).getActiveCount() == 1;
            }, () -> workers(bridge));

            try (var stream = BridgeServerIntegrationTest.SseReader.open(bridge.client("admin"), "/server/stream", null)) {
                assertEquals("ready", stream.next().event);
                endStuckRequests(bridge, 50);
                assertEquals(2, workers(bridge).getActiveCount(), "a slow client has a minute");
                endStuckRequests(bridge, 61);
                eventually(() -> workers(bridge).getActiveCount() == 1, () -> workers(bridge));
                sender.join(5_000);
                assertFalse(sender.isAlive());
                LogDistributor.get().publish(0L, "INFO", "t", "l", "still here", null);
                for (var event = stream.next(); !event.data.toString().contains("still here"); event = stream.next()) assertNotNull(event, "a stream has no such limit");
            }
            assertEquals(200, bridge.client("admin").get("/ping").status);
        }
    }

    @Test
    public void aLongQueryIsRefusedBeforeItIsWorkedOn() throws Exception {
        // Regression: it was decoded, sorted and encoded first, for up to a second per request and without credentials.
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            String v2 = JUNK.replace("Timestamp: 1", "Timestamp: " + Instant.now().getEpochSecond()) + "X-Auth-Version: 2\r\n";
            assertTrue(raw(bridge, get("/ping?q=" + "%41".repeat(1400), v2)).startsWith("HTTP/1.1 400"));
            assertTrue(raw(bridge, get("/ping?a=1" + "&a=1".repeat(64), v2)).startsWith("HTTP/1.1 400"));
            assertTrue(raw(bridge, get("/ping?a=1" + "&a=1".repeat(63), v2)).startsWith("HTTP/1.1 401"));
            assertEquals(200, query(bridge.client("admin"), "/ping?a=1" + "&a=1".repeat(63)).statusCode());
        }
    }

    @Test
    public void nothingIsForACache() throws Exception {
        try (TestBridge bridge = new TestBridge(ADMIN + "- id: none\n  permissions: []\n")) {
            SignedHttp admin = bridge.client("admin");
            for (SignedHttp.Result r : List.of(admin.get("/ping"), admin.get("/nope"), admin.get("/server/run"), bridge.client("none").get("/ping"),
                    new SignedHttp(admin.base(), "x", null).get("/ping"), new SignedHttp(admin.base(), "x", null).get("/pickup/x"))) {
                assertEquals("no-store", r.header("Cache-Control"), r.status + r.body);
            }
        }
    }

    @Test
    public void onlyThePickupPathRedeemsALink() throws Exception {
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            TokenManager.IssueResult link = bridge.tokens.issueForPolicy("p", "admin", 0L, 300);
            String target = "/" + link.pickupId + "?passkey=" + link.passkey;
            // The JDK also sends /pickup-old/... here, while a proxy may protect only /pickup/.
            assertTrue(raw(bridge, get("/pickup-old" + target, "")).startsWith("HTTP/1.1 404"));
            assertTrue(raw(bridge, get("/pickup" + target, "")).startsWith("HTTP/1.1 200"));
        }
    }

    // --- addresses ------------------------------------------------------------------------

    private static void security(TestBridge bridge, String yaml) throws IOException {
        Files.writeString(bridge.dir.resolve("security.yaml"), yaml);
        assertTrue(bridge.server.reloadConfig(), bridge.logged.toString());
    }

    @Test
    public void aProxyHeaderWithoutAnAddressIsNobody() throws Exception {
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            security(bridge, "trusted-proxies: [127.0.0.1]\n");
            assertTrue(raw(bridge, get("/ping", "X-Forwarded-For: ::1\r\n")).startsWith("HTTP/1.1 401"));
            // Regression: these were the proxy itself, which the IP filter usually lets in.
            for (String header : List.of(",", ", ,", "::1,", "127.0.0.1, ".repeat(40) + "127.0.0.1")) {
                assertTrue(raw(bridge, get("/ping", "X-Forwarded-For: " + header + "\r\n")).startsWith("HTTP/1.1 403"), header);
            }
        }
    }

    @Test
    public void aLinkLocalAddressMatchesOnEveryInterface() {
        // Regression: a blacklisted fe80::1 got in, because it arrives with the interface it came through.
        assertTrue(IpMatcher.matches("fe80::1", "fe80:0:0:0:0:0:0:1%1"));
        assertTrue(IpMatcher.matches("fe80::1%1", "fe80:0:0:0:0:0:0:1%1"));
        assertFalse(IpMatcher.matches("fe80::1%2", "fe80:0:0:0:0:0:0:1%1"));
        assertFalse(IpMatcher.matches("fe80::2", "fe80:0:0:0:0:0:0:1%1"));
        assertTrue(IpMatcher.matches("::ffff:192.0.2.1", "192.0.2.1"));
    }

    @Test
    public void aProxyIsReportedOnce() throws Exception {
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            for (String path : List.of("/ping", "/server/run", "/nope")) raw(bridge, get(path, "X-Forwarded-For: 192.0.2.1\r\n"));
            assertEquals(1, bridge.logged.stream().filter(l -> l.contains("trusted-proxies")).count(), bridge.logged.toString());
        }
    }

    // --- tokens ---------------------------------------------------------------------------

    @Test
    public void aRepeatedRequestUsesNothingUp() throws Exception {
        // Regression: whoever recorded one request could use up the token's limit with it.
        try (TestBridge bridge = new TestBridge("- id: slow\n  permissions: [\"*\"]\n  rate-limit: {burst: 3, rps: 1}\n")) {
            SignedHttp slow = bridge.client("slow");
            SignedHttp.Signed recorded = resend(slow, "/ping");
            assertEquals(200, slow.send("GET", "/ping", null, recorded).status);
            for (int i = 0; i < 20; i++) {
                SignedHttp.Result r = slow.send("GET", "/ping", null, recorded);
                assertEquals("nonce_replay", r.json().get("reason").getAsString(), r.body);
            }
            for (int i = 0; i < 2; i++) assertEquals(200, slow.get("/ping").status);

            SignedHttp.Signed throttled = resend(slow, "/ping");
            SignedHttp.Result r = slow.send("GET", "/ping", null, throttled);
            for (int i = 0; r.status == 200 && i < 5; i++) r = slow.send("GET", "/ping", null, throttled = resend(slow, "/ping"));
            assertEquals(429, r.status);
            Thread.sleep(1_100);
            assertEquals(200, slow.send("GET", "/ping", null, throttled).status, "a request that was too early can be sent again");
        }
    }

    @Test
    public void aSecretThatIsReplacedMeanwhileSignsNothing() throws Exception {
        // Regression: a stream took over the new secret if the token was rotated just after its signature was checked.
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            bridge.client("admin");
            TokenManager tokens = bridge.tokens;
            TokenManager.Token token = tokens.listTokens().get("admin-0");
            String salt = token.salt;
            String now = Long.toString(Instant.now().getEpochSecond());
            String signature = RequestSigning.hmacHex(tokens.deriveTokenKey(token.id, salt), "text");
            assertEquals(TokenManager.VerifyResult.OK, tokens.verifySignature(token.id, now, "n", signature, "text", 0L));
            assertEquals(TokenManager.VerifyResult.OK, tokens.check(token.id, salt, "n"));
            tokens.rotateToken(token.id);
            assertEquals(TokenManager.VerifyResult.NO_TOKEN, tokens.check(token.id, salt, "n"));
            assertEquals(TokenManager.VerifyResult.NO_TOKEN, tokens.commit(token.id, salt, now, "n", 0L));
        }
    }

    @Test
    public void aTokenWhosePolicyIsGoneMayDoNothing() throws Exception {
        // Regression: what it had been granted itself remained, without the policy's limits.
        try (TestBridge bridge = new TestBridge(ADMIN + "- id: limited\n  permissions: []\n  allowed-ips: [203.0.113.7]\n")) {
            SignedHttp client = bridge.client("limited");
            bridge.tokens.listTokens().get("limited-0").permissions = List.of("server.run");
            assertEquals("ip_not_allowed_for_token", client.post("/server/run", "{\"command\":\"list\"}").json().get("reason").getAsString());
            bridge.policies(ADMIN);
            assertTrue(bridge.server.reloadConfig());
            assertEquals(403, client.post("/server/run", "{\"command\":\"list\"}").status);
            assertEquals("[]", client.get("/auth/check").json().get("permissions").toString());
        }
    }

    @Test
    public void aReplayEndsWithItsAuthorization() throws Exception {
        // Regression: up to 8 MB of console output followed after the token was revoked.
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            for (int i = 0; i < 450; i++) LogDistributor.get().publish(0L, "INFO", "t", "l", "x".repeat(20_000), null);
            SignedHttp admin = bridge.client("admin");
            StringBuilder request = new StringBuilder("GET /server/stream?history=all HTTP/1.1\r\nHost: x\r\nConnection: close\r\n");
            HttpRequest signed = admin.signedGet("/server/stream?history=all").build();
            signed.headers().map().forEach((name, values) -> request.append(name).append(": ").append(values.get(0)).append("\r\n"));
            try (Socket socket = connect(bridge)) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write(request.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
                eventually(() -> LogDistributor.get().clientCount() == 1, () -> "not connected");
                Thread.sleep(300); // until the socket's buffers are full
                bridge.tokens.revokeToken("admin-0");
                String received = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(received.startsWith("HTTP/1.1 200") && received.contains("id: "), "the replay began");
                assertFalse(received.contains("event: ready"), "all of it was sent: " + received.length());
            }
        }
    }

    // --- audit log ------------------------------------------------------------------------

    @Test
    public void theAuditLogSaysWhoItWas() throws Exception {
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            SignedHttp admin = bridge.client("admin");
            bridge.executor.playerManager.online.addAll(List.of(STEVE, ALEX));

            // Regression: only the first 16 fields were listed, and a token can send others with them.
            JsonObject body = new JsonObject();
            for (int i = 0; i < 50; i++) body.addProperty("a" + i, "x".repeat(500));
            body.addProperty("player", "steve");
            assertEquals(200, admin.post("/players/ban", RequestSigning.canonicalizeJson(body)).status);
            audited(bridge, "endpoint=/players/ban", " token_id=admin-0 ", "\"player\":\"steve\"", "} player=Steve uuid=" + STEVE.uuid() + " changed=true result=success");
            assertTrue(audit(bridge).stream().allMatch(l -> l.length() < 16_000));

            // Regression: with a name and a UUID it is the UUID that counts, but the log only had the request.
            assertEquals(200, admin.post("/players/ban", "{\"player\":\"Somebody\",\"uuid\":\"" + ALEX.uuid() + "\"}").status);
            audited(bridge, "\"player\":\"Somebody\"", "} player=Alex uuid=" + ALEX.uuid() + " changed=true result=success");

            // Regression: Steve was looked up, and Alex logged.
            for (String query : List.of("player=Steve&player=Alex", "%70layer=Steve&player=Alex")) {
                assertEquals("Steve", com.google.gson.JsonParser.parseString(query(admin, "/players/info?" + query).body()).getAsJsonObject().get("name").getAsString());
            }
            audited(bridge, "endpoint=/players/info", "params={\"player\":\"Steve\"} player=Steve uuid=" + STEVE.uuid() + " result=success");
            assertTrue(audit(bridge).stream().noneMatch(l -> l.contains("/players/info") && l.contains("Alex")), String.join("\n", audit(bridge)));

            assertEquals(200, admin.post("/players/whitelist", "{\"action\":\"on\"}").status);
            audited(bridge, "params={\"action\":\"on\"} changed=true result=success");
        }
    }

    @Test
    public void theAuditLogNamesTheTokenOfARefusedRequest() throws Exception {
        // Regression: they looked like anybody's requests, and enough of those hid them.
        try (TestBridge bridge = new TestBridge(ADMIN + "- id: elsewhere\n  permissions: [\"*\"]\n  allowed-ips: [203.0.113.7]\n"
                + "- id: slow\n  permissions: [\"*\"]\n  rate-limit: {burst: 1, rps: 1}\n")) {
            SignedHttp elsewhere = bridge.client("elsewhere");
            SignedHttp slow = bridge.client("slow");
            SignedHttp revoked = bridge.client("admin");
            SignedHttp expired = bridge.client("admin");
            bridge.tokens.revokeToken("admin-2");
            bridge.tokens.listTokens().get("admin-3").expiry = 1L;
            security(bridge, "trusted-proxies: [127.0.0.1]\nrate-limits:\n  per-ip: {burst: 1000, rps: 1000}\n");
            for (int i = 0; i < 60; i++) raw(bridge, get("/x" + i, "X-Auth-Id: " + "\"".repeat(200) + "\r\nX-Forwarded-For: 192.0.2." + i + "\r\n"));
            assertTrue(audit(bridge).size() < 40, "all that this minute lists of anybody's requests");

            for (int i = 0; i < 20; i++) assertEquals("token_revoked", revoked.get("/ping").json().get("reason").getAsString());
            assertEquals("token_expired", expired.get("/ping").json().get("reason").getAsString());
            assertEquals("ip_not_allowed_for_token", elsewhere.get("/server/status").json().get("reason").getAsString());
            for (int i = 0; slow.get("/ping").status == 200 && i < 5; i++) assertTrue(i < 4, "never limited");
            assertEquals("invalid_credentials", new SignedHttp(revoked.base(), "admin-2", "00".repeat(32)).get("/world/tps").json().get("reason").getAsString());

            audited(bridge, "endpoint=/ping", " token_id=admin-2 params={} result=token_revoked");
            audited(bridge, "endpoint=/ping", " token_id=admin-3 params={} result=token_expired");
            audited(bridge, "endpoint=/server/status remote_ip=127.0.0.1 token_id=elsewhere-0 params={} result=ip_not_allowed_for_token");
            audited(bridge, "endpoint=/ping", " token_id=slow-1 params={} result=rate_limited");
            assertTrue(audit(bridge).stream().noneMatch(l -> l.contains("/world/tps") && l.contains("token_id=admin-2")), "a wrong signature proves nothing");
            AuditLogger.endMinute();
            audited(bridge, " remote_ip=127.0.0.1 token_id=admin-2 unlisted_requests=15 result=token_revoked");
        }
    }

    // --- commands -------------------------------------------------------------------------

    @Test
    public void aCommandCannotControlTheTerminal() throws Exception {
        // Regression: Minecraft prints a command's text as it is, escape sequences included.
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            SignedHttp admin = bridge.client("admin");
            for (String control : List.of("\\u001b[2J", "\\b", "\\u0000", "\\u009b31m", "\\u007f", "\\r[12:00:00]")) {
                assertEquals(400, admin.post("/server/run", "{\"command\":\"say x" + control + "\"}").status, control);
            }
            assertEquals(List.of(), bridge.executor.executed);
            assertEquals(200, admin.post("/server/run", "{\"command\":\"tellraw @a {\\n\\t\\\"text\\\":\\\"\\u00a7ahi\\\"\\r\\n}\"}").status);
        }
    }

    // --- mistakes in the configuration ----------------------------------------------------

    @Test
    public void onlyAZeroSwitchesARateLimitOff() {
        List<String> warnings = new ArrayList<>();
        assertEquals(RateLimits.DEFAULT, RateLimits.parse(java.util.Map.of(), warnings::add));
        assertEquals(new RateLimits.Bucket(0, 10), limits("{per-ip: {burst: 0}}", warnings).perIp());
        assertEquals(List.of(), warnings);
        // Regression: these switched the limit off, or were replaced by the default without a word.
        for (String mistake : List.of("{per-ip: {burst: -1}}", "{per-ip: {burst: 4294967296}}", "{per-ip: {burst: \"50\"}}", "{per-ip: {burst: 0.5}}",
                "{per-ip: 50}", "{per_ip: {burst: 50}}", "{per-ip: {bursts: 50}}", "50")) {
            warnings.clear();
            assertEquals(RateLimits.DEFAULT, limits(mistake, warnings), mistake);
            assertEquals(1, warnings.size(), mistake + warnings);
        }
    }

    private static RateLimits limits(String yaml, List<String> warnings) {
        java.util.Map<String, Object> security = Config.yaml().load("rate-limits: " + yaml);
        return RateLimits.parse(security, warnings::add);
    }

    @Test
    public void whatIsThereTwiceIsAMistake() throws Exception {
        try (TestBridge bridge = new TestBridge(ADMIN)) {
            SignedHttp admin = bridge.client("admin");
            // Regression: the last one counted, here the one that lets everybody in.
            Files.writeString(bridge.dir.resolve("security.yaml"), "ips:\n  mode: whitelist\n  list: [203.0.113.7]\nips:\n  mode: blacklist\n  list: []\n");
            assertFalse(bridge.server.reloadConfig());
            assertTrue(bridge.logged.stream().anyMatch(l -> l.contains("found duplicate key ips")), bridge.logged.toString());
            Files.writeString(bridge.dir.resolve("security.yaml"), "min-auth-version: 1\n");

            for (String policies : List.of(ADMIN + "- id: admin\n  permissions: []\n", ADMIN + "  permissions: []\n", ADMIN + "  allowed-ips: [203.0.113.7]\n  allowed-ips: [127.0.0.1]\n")) {
                bridge.policies(policies);
                assertFalse(bridge.server.reloadConfig(), policies);
                assertEquals(200, admin.get("/ping").status, "nothing changed");
            }
            assertTrue(bridge.logged.stream().anyMatch(l -> l.contains("more than one policy 'admin'")), bridge.logged.toString());

            // What a policy takes over from another one can still be replaced.
            bridge.policies("- &base\n  id: admin\n  permissions: [\"*\"]\n- <<: *base\n  id: other\n  allowed-ips: [203.0.113.7]\n");
            assertTrue(bridge.server.reloadConfig(), bridge.logged.toString());
            assertEquals("ip_not_allowed_for_token", bridge.client("other").get("/ping").json().get("reason").getAsString());

            // config.yaml has nothing that decides who gets in, so the bridge starts, with what it always took.
            Files.writeString(bridge.dir.resolve("config.yaml"), "port: 0\ndebug: true\ndebug: false\n");
            List<String> logged = new ArrayList<>();
            assertFalse(Config.load(bridge.dir, entry -> logged.add(entry.message())).isDebug());
            assertTrue(logged.stream().anyMatch(l -> l.endsWith("found duplicate key debug in line 3. The last one counts")), logged.toString());
        }
    }
}
