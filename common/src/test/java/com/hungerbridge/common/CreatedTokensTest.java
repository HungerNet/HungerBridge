package com.hungerbridge.common;

import com.google.gson.JsonObject;
import com.hungerbridge.common.message.BridgeMessage;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code created-tokens} of a policy, and what an issuer needs to look after many tokens. */
public final class CreatedTokensTest {

    private static final String POLICIES = """
            - id: issuer
              permissions: ["tokens.create", "tokens.list", "tokens.rotate", "tokens.revoke", "server.ping", "server.status", "players.list"]
              rate-limit: {burst: 100, rps: 1}
              created-tokens:
                max: 3
                rate-limit: {burst: 5, rps: 1}
            - id: plain
              permissions: ["tokens.create", "server.ping"]
            """;

    private static JsonObject ok(SignedHttp.Result result) {
        assertEquals(200, result.status, result.body);
        return result.json();
    }

    private static void refused(SignedHttp.Result result, int status, String reason) {
        assertEquals(status, result.status, result.body);
        if (reason != null) assertEquals(reason, result.json().get("reason").getAsString());
    }

    private static SignedHttp client(TestBridge bridge, JsonObject created) {
        return new SignedHttp("http://127.0.0.1:" + bridge.server.getPort(), created.get("token_id").getAsString(), created.get("token_secret").getAsString());
    }

    private static int allowedAtOnce(SignedHttp client) throws Exception {
        for (int i = 0; ; i++) if (client.get("/ping").status == 429) return i;
    }

    @Test
    public void everyCreatedTokenCanHaveALimitOfItsOwn() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            SignedHttp slow = client(bridge, ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"],\"rate_limit\":{\"burst\":2,\"rps\":1}}")));
            SignedHttp full = client(bridge, ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\",\"tokens.create\"]}")));
            assertEquals(2, allowedAtOnce(slow));
            assertEquals("0", slow.get("/ping").header("X-RateLimit-Remaining"));
            SignedHttp.Result first = full.get("/ping");
            assertEquals("5", first.header("X-RateLimit-Limit"));
            assertEquals("4", first.header("X-RateLimit-Remaining"));
            assertEquals("1", first.header("X-RateLimit-Reset"));
            assertEquals("{\"burst\":5,\"rps\":1}", full.get("/auth/check").json().get("rate_limit").toString());
            // None of that is the issuer's.
            assertEquals("97", issuer.get("/ping").header("X-RateLimit-Remaining"));

            refused(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"],\"rate_limit\":{\"burst\":6,\"rps\":1}}"), 403, "rate_limit_too_high");
            refused(bridge.client("plain").post("/auth/tokens", "{\"permissions\":[\"server.ping\"],\"rate_limit\":{\"burst\":1,\"rps\":1}}"), 403, "rate_limit_too_high");
            for (String wrong : List.of("5", "{\"burst\":0,\"rps\":1}", "{\"burst\":1}", "{\"burst\":1,\"rps\":1,\"more\":1}")) {
                refused(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"],\"rate_limit\":" + wrong + "}"), 400, null);
            }
        }
    }

    @Test
    public void aChainNeverGetsAHigherLimit() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp child = client(bridge, ok(bridge.client("issuer").post("/auth/tokens",
                    "{\"permissions\":[\"server.ping\",\"tokens.create\"],\"rate_limit\":{\"burst\":4,\"rps\":1}}")));
            refused(child.post("/auth/tokens", "{\"permissions\":[\"server.ping\"],\"rate_limit\":{\"burst\":5,\"rps\":1}}"), 403, "rate_limit_too_high");
            SignedHttp grandchild = client(bridge, ok(child.post("/auth/tokens", "{\"permissions\":[\"server.ping\"]}")));
            assertEquals(4, allowedAtOnce(grandchild));
        }
    }

    @Test
    public void thePolicySaysHowManyAndFromWhere() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            SignedHttp child = client(bridge, ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"]}")));
            for (int i = 0; i < 2; i++) ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"]}"));
            refused(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"]}"), 403, "too_many_tokens");
            assertEquals("{\"max\":3,\"used\":3,\"rate_limit\":{\"burst\":5,\"rps\":1}}", issuer.get("/auth/check").json().get("created_tokens").toString());
            assertTrue(child.get("/auth/check").json().get("created_tokens").isJsonNull());

            // The issuer only from its backend, the tokens that it creates from anywhere.
            bridge.policies(POLICIES.replace("    max: 3\n", "    max: 3\n    allowed-ips: [0.0.0.0/0]\n").replace("  created-tokens:", "  allowed-ips: [10.0.0.5]\n  created-tokens:"));
            assertTrue(bridge.server.reloadConfig(), bridge.logged.toString());
            refused(issuer.get("/ping"), 403, "ip_not_allowed_for_token");
            assertEquals(200, child.get("/ping").status);
            assertEquals("[\"0.0.0.0/0\"]", child.get("/auth/check").json().get("allowed_ips").toString());
        }
    }

    @Test
    public void aMistakeInCreatedTokensIsNotIgnored() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            for (String wrong : List.of("[]", "{maximum: 5}", "{max: 0}", "{max: 5001}", "{rate-limit: {burst: 5}}", "{allowed-ips: [example.com]}")) {
                bridge.policies("- id: issuer\n  permissions: [\"server.ping\"]\n  created-tokens: " + wrong + "\n");
                assertFalse(bridge.server.reloadConfig(), wrong);
            }
        }
    }

    @Test
    public void aRequestSentAgainCreatesNoSecondToken() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            String request = "{\"name\":\"alice\",\"permissions\":[\"server.ping\"],\"request_id\":\"grant-0001\"}";
            JsonObject first = ok(issuer.post("/auth/tokens", request));
            assertEquals(first, ok(issuer.post("/auth/tokens", request)));
            assertEquals(1, issuer.get("/auth/tokens").json().getAsJsonArray("tokens").size());
            refused(issuer.post("/auth/tokens", request.replace("server.ping", "players.list")), 403, "request_id_used");
            refused(issuer.post("/auth/tokens", request.replace("grant-0001", "no spaces please")), 400, null);
            // Another token's requests are its own.
            assertNotEquals(first.get("token_id"), ok(bridge.client("issuer").post("/auth/tokens", request)).get("token_id"));
            // A secret that was replaced since then doesn't go out a second time.
            ok(issuer.post("/auth/tokens/rotate", "{\"token_id\":\"" + first.get("token_id").getAsString() + "\"}"));
            refused(issuer.post("/auth/tokens", request), 403, "request_id_used");
        }
    }

    @Test
    public void rotatingWithAnOverlapKeepsTheTokensItCreated() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            SignedHttp child = client(bridge, ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"]}")));
            JsonObject rotated = ok(issuer.post("/auth/tokens/rotate", "{\"overlap_seconds\":600,\"token_id\":\"issuer-0\"}"));
            assertEquals(0, rotated.get("also_ended").getAsInt());
            assertEquals(Instant.now().getEpochSecond() + 600, rotated.get("previous_secret_until").getAsLong(), 10);
            assertEquals(200, issuer.get("/ping").status);
            assertEquals(200, client(bridge, rotated).get("/ping").status);
            assertEquals(200, child.get("/ping").status);
            refused(issuer.post("/auth/tokens/rotate", "{\"overlap_seconds\":604801,\"token_id\":\"issuer-0\"}"), 400, null);

            List<BridgeMessage> out = CommonCommandHandler.handle(bridge.server, new String[]{"token", "rotate", "issuer-0", "60"});
            assertTrue(out.toString().contains("another 60 seconds"), out.toString());
            assertEquals(200, child.get("/ping").status);
            assertEquals(401, issuer.get("/ping").status, "the secret before the last one");
            for (String wrong : List.of("-1", "soon", "604801")) {
                assertTrue(CommonCommandHandler.handle(bridge.server, new String[]{"token", "rotate", "issuer-0", wrong}).toString().contains("overlapSeconds must be"));
            }
        }
    }

    @Test
    public void aCreatedTokenCanBeChanged() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            JsonObject created = ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\",\"players.list\",\"tokens.create\"]}"));
            String id = "\"token_id\":\"" + created.get("token_id").getAsString() + "\"";
            SignedHttp child = client(bridge, created);
            JsonObject below = ok(child.post("/auth/tokens", "{\"permissions\":[\"players.list\"]}"));
            SignedHttp grandchild = client(bridge, below);

            JsonObject changed = ok(issuer.post("/auth/tokens/update", "{\"expiry_seconds\":60,\"name\":\"alice\",\"permissions\":[\"server.ping\",\"server.status\"],\"rate_limit\":{\"burst\":2,\"rps\":1}," + id + "}")).getAsJsonObject("token");
            assertEquals("[\"server.ping\",\"server.status\"]", changed.get("permissions").toString());
            assertEquals("alice", changed.get("name").getAsString());
            assertEquals("{\"burst\":2,\"rps\":1}", changed.get("rate_limit").toString());
            assertEquals(Instant.now().getEpochSecond() + 60, changed.get("expiry").getAsLong(), 10);
            assertEquals(200, child.get("/ping").status);
            assertEquals(403, child.get("/players/list").status);
            // Nothing that it created can do more than it any longer.
            refused(grandchild.get("/players/list"), 401, "token_revoked");

            refused(issuer.post("/auth/tokens/update", "{\"permissions\":[\"server.run\"]," + id + "}"), 403, "permission_not_held");
            refused(issuer.post("/auth/tokens/update", "{" + id + "}"), 400, null);
            refused(issuer.post("/auth/tokens/update", "{\"name\":\"me\",\"token_id\":\"issuer-0\"}"), 404, "token_not_found");
            refused(bridge.client("plain").post("/auth/tokens/update", "{\"name\":\"mine\"," + id + "}"), 404, "token_not_found");
            ok(issuer.post("/auth/tokens/revoke", "{" + id + "}"));
            refused(issuer.post("/auth/tokens/update", "{\"name\":\"bob\"," + id + "}"), 403, "token_not_active");
        }
    }

    @Test
    public void aTokenBelowAnotherIsNotLiftedAboveIt() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            SignedHttp child = client(bridge, ok(issuer.post("/auth/tokens", "{\"expiry_seconds\":100,\"permissions\":[\"server.ping\",\"tokens.create\"]}")));
            String below = "\"token_id\":\"" + ok(child.post("/auth/tokens", "{\"permissions\":[\"server.ping\"]}")).get("token_id").getAsString() + "\"";
            refused(issuer.post("/auth/tokens/update", "{\"permissions\":[\"players.list\"]," + below + "}"), 403, "permission_not_held");
            refused(issuer.post("/auth/tokens/update", "{\"expiry_seconds\":0," + below + "}"), 403, "expiry_too_late");
            refused(issuer.post("/auth/tokens/update", "{\"expiry_seconds\":200," + below + "}"), 403, "expiry_too_late");
        }
    }

    @Test
    public void usageIsCountedPerToken() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            SignedHttp child = client(bridge, ok(issuer.post("/auth/tokens", "{\"permissions\":[\"server.ping\"],\"rate_limit\":{\"burst\":2,\"rps\":1}}")));
            assertEquals(2, allowedAtOnce(child));
            // Nobody else can raise it.
            new SignedHttp(child.base(), issuer.get("/auth/tokens").json().getAsJsonArray("tokens").get(0).getAsJsonObject().get("token_id").getAsString(), "00".repeat(32)).get("/ping");
            JsonObject usage = issuer.get("/auth/tokens").json().getAsJsonArray("tokens").get(0).getAsJsonObject().getAsJsonObject("usage");
            assertEquals(2, usage.get("requests").getAsInt());
            assertEquals(1, usage.get("limited").getAsInt());
            assertEquals(Instant.now().getEpochSecond(), usage.get("last_used").getAsLong(), 10);
            assertTrue(CommonCommandHandler.handle(bridge.server, new String[]{"token", "list"}).toString().contains("2 requests"));
        }
    }

    @Test
    public void theConsoleSaysWhatToDoAboutATakenId() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            String[] create = {"token", "create", "bot", "plain"};
            assertTrue(CommonCommandHandler.handle(bridge.server, create).toString().contains("If nobody uses it by then, the token is removed"));
            assertTrue(CommonCommandHandler.handle(bridge.server, new String[]{"token", "list"}).toString().contains("waiting for its pickup"));
            String again = CommonCommandHandler.handle(bridge.server, create).toString();
            assertTrue(again.contains("/hb token rotate bot") && again.contains("/hb token remove bot"), again);
            assertTrue(Files.exists(bridge.dir.resolve("storage/usage.json")));
        }
    }
}
