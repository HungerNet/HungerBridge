package com.hungerbridge.common;

import com.google.gson.JsonObject;
import com.hungerbridge.common.message.BridgeMessage;
import com.hungerbridge.common.security.Permissions;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** {@code /auth/tokens}: a token can create and manage others, but none that can do more than it. */
public final class TokenMintingTest {

    private static final String POLICIES = """
            - id: admin
              permissions: ["*"]
            - id: issuer
              permissions: ["tokens.create", "server.*", "players.list", "players.info", "world.tps"]
            - id: manager
              permissions: ["tokens.create", "tokens.list", "tokens.rotate", "tokens.revoke", "server.ping"]
            - id: wild
              permissions: ["tokens.*", "server.*"]
            - id: limited
              permissions: ["tokens.create", "server.run", "server.ping"]
              allowed-commands: [list]
              rate-limit: {burst: 3, rps: 1}
            - id: elsewhere
              permissions: ["*"]
              allowed-ips: [10.0.0.5]
            """;

    private static String request(Long expiry, String... permissions) {
        return "{" + (expiry == null ? "" : "\"expiry_seconds\":" + expiry + ",") + "\"permissions\":["
                + Stream.of(permissions).map(p -> "\"" + p + "\"").collect(Collectors.joining(",")) + "]}";
    }

    private static JsonObject mint(SignedHttp by, Long expiry, String... permissions) throws Exception {
        SignedHttp.Result result = by.post("/auth/tokens", request(expiry, permissions));
        assertEquals(200, result.status, result.body);
        assertEquals("no-store", result.header("Cache-Control"));
        return result.json();
    }

    private static SignedHttp client(TestBridge bridge, JsonObject minted) {
        return new SignedHttp("http://127.0.0.1:" + bridge.server.getPort(), minted.get("token_id").getAsString(), minted.get("token_secret").getAsString());
    }

    private static void refused(SignedHttp by, String reason, Long expiry, String... permissions) throws Exception {
        SignedHttp.Result result = by.post("/auth/tokens", request(expiry, permissions));
        assertEquals(403, result.status, result.body);
        assertEquals(reason, result.json().get("reason").getAsString());
    }

    private static String permissions(SignedHttp client) throws Exception {
        return client.get("/auth/check").json().get("permissions").toString();
    }

    @Test
    public void aMintedTokenHasOnlyWhatWasAskedFor() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            JsonObject minted = mint(bridge.client("issuer"), 60L, "players.list", "players.list");
            assertEquals("[\"players.list\"]", minted.get("permissions").toString());
            assertTrue(Math.abs(minted.get("expiry").getAsLong() - Instant.now().getEpochSecond() - 60) < 10);
            SignedHttp client = client(bridge, minted);
            assertEquals("[\"players.list\"]", permissions(client));
            assertEquals(200, client.get("/players/list").status);
            assertEquals(403, client.get("/ping").status);
            assertEquals(403, client.post("/auth/tokens", request(null, "players.list")).status);
            // Without an expiry it is one day.
            assertTrue(Math.abs(mint(bridge.client("issuer"), null, "world.tps").get("expiry").getAsLong() - Instant.now().getEpochSecond() - 86_400) < 10);
            assertEquals(0L, mint(bridge.client("issuer"), 0L, "world.tps").get("expiry").getAsLong());
        }
    }

    @Test
    public void onlyTheNodeItselfOrEverythingAllowsMinting() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            assertEquals(403, bridge.client("wild").post("/auth/tokens", request(null, "server.ping")).status);
            assertTrue(bridge.logged.stream().anyMatch(l -> l.contains("'tokens.*' of policy 'wild' does not include tokens.create")), bridge.logged.toString());
            assertEquals("[\"*\"]", permissions(client(bridge, mint(bridge.client("admin"), null, "*"))));
        }
    }

    @Test
    public void nothingBeyondTheCreatorsPermissionsCanBeGranted() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            for (String node : List.of("*", "server.run", "server.stop", "tokens.rotate", "players.*", "players.ban", "world.*", "world.mspt", "system.cpu", "tokens.*")) {
                refused(issuer, "permission_not_held", null, "players.list", node);
            }
            assertEquals(1, bridge.tokens.listTokens().size(), "a refused request created a token");
            mint(issuer, null, "server.*", "server.log", "tokens.create");
        }
    }

    @Test
    public void aChainNeverGetsMoreThanItsBeginning() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp child = client(bridge, mint(bridge.client("issuer"), 100L, "tokens.create", "players.list"));
            refused(child, "permission_not_held", null, "server.ping");
            refused(child, "expiry_too_late", 0L, "players.list");
            refused(child, "expiry_too_late", 200L, "players.list");
            JsonObject grandchild = mint(child, null, "players.list");
            assertTrue(grandchild.get("expiry").getAsLong() <= Instant.now().getEpochSecond() + 100);
            assertEquals("[\"players.list\"]", permissions(client(bridge, grandchild)));
        }
    }

    @Test
    public void theLimitsOfThePolicyApplyToMintedTokens() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp limited = bridge.client("limited");
            SignedHttp child = client(bridge, mint(limited, null, "server.run", "server.ping"));
            assertEquals(403, child.post("/server/run", "{\"command\":\"op Steve\"}").status);
            // One bucket for both: three requests at once, whoever sends them.
            int throttled = 0;
            for (int i = 0; i < 4; i++) if (child.get("/ping").status == 429) throttled++;
            assertTrue(throttled >= 2, "a minted token got a rate limit of its own");
            assertEquals(429, limited.get("/ping").status);
        }
        try (TestBridge bridge = new TestBridge(POLICIES.replace("10.0.0.5", "127.0.0.1"))) {
            SignedHttp child = client(bridge, mint(bridge.client("elsewhere"), null, "server.ping"));
            assertEquals(200, child.get("/ping").status);
            bridge.policies(POLICIES);
            assertTrue(bridge.server.reloadConfig());
            assertEquals("ip_not_allowed_for_token", child.get("/ping").json().get("reason").getAsString());
        }
    }

    @Test
    public void aSmallerPolicyCountsForMintedTokensToo() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp child = client(bridge, mint(bridge.client("issuer"), null, "server.*", "players.list"));
            bridge.policies("- id: issuer\n  permissions: [\"server.ping\", \"server.run\", \"system.*\"]\n");
            assertTrue(bridge.server.reloadConfig());
            assertEquals("[\"server.ping\"]", permissions(child));
            assertEquals(403, child.get("/players/list").status);
            bridge.policies("- id: other\n  permissions: [\"*\"]\n");
            assertTrue(bridge.server.reloadConfig());
            assertEquals("[]", permissions(child));
            assertEquals(403, child.get("/ping").status);
        }
    }

    @Test
    public void mintedTokensEndWithTheirCreator() throws Exception {
        for (String how : List.of("revoke", "rotate", "remove")) {
            try (TestBridge bridge = new TestBridge(POLICIES)) {
                SignedHttp issuer = bridge.client("issuer");
                SignedHttp child = client(bridge, mint(issuer, null, "tokens.create", "server.ping"));
                SignedHttp grandchild = client(bridge, mint(child, null, "server.ping"));
                SignedHttp other = client(bridge, mint(bridge.client("issuer"), null, "server.ping"));
                assertEquals(200, grandchild.get("/ping").status);
                List<BridgeMessage> out = CommonCommandHandler.handle(bridge.server, new String[]{"token", how, "issuer-0"});
                assertTrue(out.toString().contains("2 tokens created with it"), out.toString());
                String reason = how.equals("remove") ? "invalid_credentials" : "token_revoked";
                for (SignedHttp client : List.of(child, grandchild)) assertEquals(reason, client.get("/ping").json().get("reason").getAsString(), how);
                assertEquals(200, other.get("/ping").status);
                // Also after a restart.
                TokenManager again = new TokenManager(bridge.dir, null);
                assertEquals(0, again.mintedFrom("issuer-0").size());
                again.shutdown();
            }
        }
    }

    @Test
    public void aRequestSignedWithAnOldSecretMintsNothing() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            bridge.client("issuer");
            String salt = bridge.tokens.listTokens().get("issuer-0").salt;
            bridge.tokens.rotateToken("issuer-0"); // after the request was authenticated
            TokenManager.TokenException e = assertThrows(TokenManager.TokenException.class,
                    () -> bridge.tokens.mint("issuer-0", salt, List.of("*"), List.of("server.ping"), null, null));
            assertEquals(TokenManager.TokenException.Reason.CALLER_NOT_USABLE, e.reason);
        }
    }

    @Test
    public void theNumberOfMintedTokensIsLimited() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp issuer = bridge.client("issuer");
            SignedHttp child = client(bridge, mint(issuer, null, "tokens.create", "server.ping"));
            TokenManager.Token root = bridge.tokens.listTokens().get("issuer-0");
            String last = null;
            for (int i = 1; i < TokenManager.MAX_MINTED; i++) {
                last = bridge.tokens.mint(root.id, root.salt, List.of("*"), List.of("server.ping"), null, null).id;
            }
            refused(issuer, "too_many_tokens", null, "server.ping");
            refused(child, "too_many_tokens", null, "server.ping");
            mint(bridge.client("issuer"), null, "server.ping");
            bridge.tokens.revokeToken(last); // makes room, and is forgotten then
            mint(child, null, "server.ping");
            assertFalse(bridge.tokens.listTokens().containsKey(last));
        }
    }

    @Test
    public void invalidRequestsAreRefused() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp admin = bridge.client("admin");
            for (String body : List.of("", "{}", "{\"permissions\":[]}", "{\"permissions\":\"*\"}", "{\"permissions\":[1]}", "{\"permissions\":[null]}",
                    "{\"permissions\":null}", request(null, "server.fly"), request(null, " server.ping"), request(null, ""), request(-1L, "server.ping"),
                    request(TokenManager.MAX_EXPIRY_SECONDS + 1, "server.ping"), "{\"expiry_seconds\":\"60\",\"permissions\":[\"server.ping\"]}",
                    "{\"expiry_seconds\":null,\"permissions\":[\"server.ping\"]}", "{\"permissions\":[\"server.ping\"],\"policy_id\":\"admin\"}",
                    "{\"name\":\"\",\"permissions\":[\"server.ping\"]}", "{\"name\":\" a\",\"permissions\":[\"server.ping\"]}",
                    "{\"name\":\"a\\nb\",\"permissions\":[\"server.ping\"]}", "{\"name\":\"" + "a".repeat(65) + "\",\"permissions\":[\"server.ping\"]}")) {
                SignedHttp.Result result = admin.post("/auth/tokens", body);
                assertEquals(400, result.status, body + " -> " + result.body);
            }
            assertEquals(405, admin.get("/auth/tokens/rotate").status);
            assertEquals(1, bridge.tokens.listTokens().size());
        }
    }

    @Test
    public void theAuditLogNamesBothTokensAndNoSecret() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            JsonObject minted = mint(bridge.client("issuer"), 60L, "server.ping");
            String id = minted.get("token_id").getAsString();
            String secret = minted.get("token_secret").getAsString();
            // The entry is written after the response.
            String audit = "";
            for (int i = 0; i < 100 && !audit.contains("created=" + id); i++) {
                Thread.sleep(20);
                try (Stream<Path> files = Files.exists(bridge.dir.resolve("logs")) ? Files.list(bridge.dir.resolve("logs")) : Stream.empty()) {
                    for (Path file : files.toList()) audit = Files.readString(file);
                }
            }
            assertTrue(audit.contains("token_id=issuer-0") && audit.contains("created=" + id + " result=success"), audit);
            assertTrue(bridge.logged.stream().anyMatch(l -> l.contains("Token issuer-0 created token " + id)));
            assertFalse(audit.contains(secret) || bridge.logged.toString().contains(secret));
            try (Stream<Path> files = Files.walk(bridge.dir)) {
                for (Path file : files.filter(f -> Files.isRegularFile(f) && !f.endsWith("master.key")).toList()) {
                    assertFalse(Files.readString(file).contains(secret), file.toString());
                }
            }
        }
    }

    private static String id(JsonObject minted) {
        return minted.get("token_id").getAsString();
    }

    private static SignedHttp.Result on(SignedHttp by, String action, String id) throws Exception {
        return by.post("/auth/tokens/" + action, "{\"token_id\":\"" + id + "\"}");
    }

    @Test
    public void aTokenListsOnlyThoseThatGoBackToIt() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp manager = bridge.client("manager");
            assertEquals("[]", manager.get("/auth/tokens").json().get("tokens").toString());
            SignedHttp.Result named = manager.post("/auth/tokens", "{\"name\":\"my dashboard\",\"permissions\":[\"tokens.create\",\"tokens.list\",\"server.ping\"]}");
            SignedHttp child = client(bridge, named.json());
            JsonObject grandchild = mint(child, null, "server.ping");
            mint(bridge.client("manager"), null, "server.ping");
            String all = manager.get("/auth/tokens").body;
            assertEquals(2, manager.get("/auth/tokens").json().getAsJsonArray("tokens").size());
            assertTrue(all.contains("\"name\":\"my dashboard\"") && all.contains("\"created_by\":\"manager-0\""), all);
            assertFalse(all.contains("secret") || all.contains("salt"), all);
            JsonObject only = child.get("/auth/tokens").json().getAsJsonArray("tokens").get(0).getAsJsonObject();
            assertEquals(id(grandchild), id(only));
            assertEquals("active", only.get("status").getAsString());
            assertTrue(only.get("name").isJsonNull());
            assertEquals("[\"server.ping\"]", only.get("permissions").toString());
            assertEquals(1, child.get("/auth/tokens").json().getAsJsonArray("tokens").size());
            // The wildcard allows looking, nothing else.
            SignedHttp wild = bridge.client("wild");
            assertEquals(200, wild.get("/auth/tokens").status);
            for (String action : List.of("rotate", "revoke", "remove")) assertEquals(403, on(wild, action, "wild-4").status, action);
            assertTrue(CommonCommandHandler.handle(bridge.server, new String[]{"token", "list"}).toString().contains("created by manager-0 as \"my dashboard\""));
        }
    }

    @Test
    public void otherTokensCanNeitherBeChangedNorFound() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp admin = bridge.client("admin");
            SignedHttp manager = bridge.client("manager");
            JsonObject sibling = mint(manager, null, "server.ping");
            JsonObject child = mint(manager, null, "tokens.rotate", "tokens.revoke", "server.ping");
            for (String action : List.of("rotate", "revoke", "remove")) {
                String unknown = on(manager, action, "nobody").body;
                assertEquals("token_not_found", on(manager, action, "nobody").json().get("reason").getAsString());
                // Whoever created it, a sibling, and also "*" has no power over tokens that don't go back to it.
                assertEquals(unknown, on(manager, action, "admin-0").body);
                assertEquals(unknown, on(client(bridge, child), action, "manager-1").body);
                assertEquals(unknown, on(client(bridge, child), action, id(sibling)).body);
                assertEquals(404, on(admin, action, "manager-1").status);
                assertEquals(400, manager.post("/auth/tokens/" + action, "{}").status, "an id left out must not mean oneself");
                assertEquals(400, manager.post("/auth/tokens/" + action, "{\"id\":\"x\",\"token_id\":\"manager-1\"}").status);
            }
            assertEquals(200, admin.get("/ping").status);
            assertEquals(200, manager.get("/ping").status);
            assertEquals(200, client(bridge, sibling).get("/ping").status);
        }
    }

    @Test
    public void rotatingGivesANewSecretAndNothingElse() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp manager = bridge.client("manager");
            JsonObject child = mint(manager, 600L, "tokens.create", "server.ping");
            SignedHttp grandchild = client(bridge, mint(client(bridge, child), null, "server.ping"));
            JsonObject rotated = on(manager, "rotate", id(child)).json();
            assertEquals(id(child), id(rotated));
            assertEquals(child.get("expiry"), rotated.get("expiry"));
            assertEquals(child.get("permissions"), rotated.get("permissions"));
            assertEquals(1, rotated.get("also_ended").getAsInt());
            assertEquals("invalid_credentials", client(bridge, child).get("/ping").json().get("reason").getAsString());
            assertEquals("token_revoked", grandchild.get("/ping").json().get("reason").getAsString());
            assertEquals(200, client(bridge, rotated).get("/ping").status);
            // Itself: the secret that signed the request is the old one from then on.
            JsonObject own = on(manager, "rotate", "manager-0").json();
            assertEquals(401, manager.get("/ping").status);
            assertEquals(200, client(bridge, own).get("/ping").status);
            // An ended token doesn't come back to life.
            SignedHttp.Result ended = on(client(bridge, own), "rotate", id(child));
            assertEquals(403, ended.status);
            assertEquals("token_not_active", ended.json().get("reason").getAsString());
        }
    }

    @Test
    public void revokingAndRemovingEndATokenAndThoseItCreated() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            SignedHttp manager = bridge.client("manager");
            for (String action : List.of("revoke", "remove")) {
                JsonObject child = mint(manager, null, "tokens.create", "server.ping");
                SignedHttp grandchild = client(bridge, mint(client(bridge, child), null, "server.ping"));
                JsonObject result = on(manager, action, id(child)).json();
                assertTrue(result.get("changed").getAsBoolean());
                assertEquals(1, result.get("also_ended").getAsInt());
                for (SignedHttp ended : List.of(client(bridge, child), grandchild)) assertEquals(401, ended.get("/ping").status);
                assertEquals(action.equals("revoke"), bridge.tokens.listTokens().containsKey(id(child)));
                if (action.equals("revoke")) assertFalse(on(manager, action, id(child)).json().get("changed").getAsBoolean());
                else assertEquals(404, on(manager, action, id(child)).status);
            }
            assertEquals(200, on(manager, "revoke", "manager-0").status);
            assertEquals("token_revoked", manager.get("/ping").json().get("reason").getAsString());
            audited(bridge, "endpoint=/auth/tokens/revoke", "token_id=manager-0", "target=manager-0 result=success");
        }
    }

    @Test
    public void aRequestSignedWithAnOldSecretChangesNothing() throws Exception {
        try (TestBridge bridge = new TestBridge(POLICIES)) {
            bridge.client("manager");
            String salt = bridge.tokens.listTokens().get("manager-0").salt;
            bridge.tokens.rotateToken("manager-0"); // after the request was authenticated
            assertThrows(TokenManager.TokenException.class, () -> bridge.tokens.rotateAs("manager-0", salt, "manager-0", 0L));
            assertThrows(TokenManager.TokenException.class, () -> bridge.tokens.revokeAs("manager-0", salt, "manager-0"));
            assertThrows(TokenManager.TokenException.class, () -> bridge.tokens.removeAs("manager-0", salt, "manager-0"));
            assertFalse(bridge.tokens.listTokens().get("manager-0").revoked);
        }
    }

    /** Waits for an audit entry with all {@code parts}: it is written after the response. */
    private static void audited(TestBridge bridge, String... parts) throws Exception {
        String audit = "";
        for (int i = 0; i < 100; i++) {
            try (Stream<Path> files = Files.exists(bridge.dir.resolve("logs")) ? Files.list(bridge.dir.resolve("logs")) : Stream.empty()) {
                for (Path file : files.toList()) audit = Files.readString(file);
            }
            if (audit.lines().anyMatch(line -> Stream.of(parts).allMatch(line::contains))) return;
            Thread.sleep(20);
        }
        fail(audit);
    }

    @Test
    public void whatTwoListsBothGrant() {
        assertEquals(List.of("world.tps", "server.run"), Permissions.intersect(List.of("*"), List.of("world.tps", "server.run")));
        assertEquals(List.of("server.log"), Permissions.intersect(List.of("server.*", "world.*"), List.of("server.log", "server.run", "players.*")));
        assertEquals(List.of("world.*"), Permissions.intersect(List.of("world.*"), List.of("world.*", "world.tps")).subList(0, 1));
        assertEquals(List.of(), Permissions.intersect(null, List.of("*")));
    }
}
