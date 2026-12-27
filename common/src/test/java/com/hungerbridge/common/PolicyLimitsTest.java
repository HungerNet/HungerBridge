package com.hungerbridge.common;

import com.google.gson.JsonObject;
import com.hungerbridge.common.message.BridgeMessage;
import com.hungerbridge.common.security.AllowedCommands;
import com.hungerbridge.common.security.TokenManager;
import com.hungerbridge.common.stream.LogDistributor;
import com.hungerbridge.common.testing.FakeExecutor;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What a policy can take away from its tokens, and the life of a token's pickup link. */
public final class PolicyLimitsTest {

    private static final String FREE = "- id: free\n  permissions: [\"*\"]\n";

    private static String command(String command) {
        return "{\"command\":\"" + command + "\"}";
    }

    @Test
    public void aPolicyCanLimitWhereItsTokensConnectFrom() throws Exception {
        try (TestBridge bridge = new TestBridge(FREE
                + "- id: elsewhere\n  permissions: [\"*\"]\n  allowed-ips: [203.0.113.7]\n"
                + "- id: here\n  permissions: [\"*\"]\n  allowed-ips: [127.0.0.0/8, 10.0.0.5]\n"
                + "- id: nowhere\n  permissions: [\"*\"]\n  allowed-ips: []\n")) {
            for (String policy : List.of("elsewhere", "nowhere")) {
                SignedHttp.Result refused = bridge.client(policy).get("/ping");
                assertEquals(403, refused.status, refused.body);
                assertEquals("ip_not_allowed_for_token", refused.json().get("reason").getAsString());
            }
            assertEquals(200, bridge.client("free").get("/ping").status);
            SignedHttp here = bridge.client("here");
            assertEquals(200, here.get("/ping").status);
            assertEquals("[\"127.0.0.0/8\",\"10.0.0.5\"]", here.get("/auth/check").json().get("allowed_ips").toString());
            assertTrue(bridge.client("free").get("/auth/check").json().get("allowed_ips").isJsonNull());
        }
    }

    @Test
    public void theAddressIsOnlyCheckedForWhoeverHoldsTheSecret() throws Exception {
        try (TestBridge bridge = new TestBridge("- id: elsewhere\n  permissions: [\"*\"]\n  allowed-ips: [203.0.113.7]\n")) {
            bridge.client("elsewhere");
            SignedHttp forger = new SignedHttp("http://127.0.0.1:" + bridge.server.getPort(), "elsewhere-0", "00".repeat(32));
            assertEquals("invalid_credentials", forger.get("/ping").json().get("reason").getAsString());
        }
    }

    @Test
    public void anOpenStreamEndsWhenThePolicyNoLongerAllowsTheAddress() throws Exception {
        try (TestBridge bridge = new TestBridge(FREE)) {
            SignedHttp client = bridge.client("free");
            try (var sse = BridgeServerIntegrationTest.SseReader.open(client, "/server/stream", null)) {
                assertEquals("ready", sse.next().event);
                bridge.policies(FREE + "  allowed-ips: [203.0.113.7]\n");
                assertTrue(bridge.server.reloadConfig());
                LogDistributor.get().publish(1L, "INFO", "t", "l", "secret", null);
                for (var event = sse.next(); event != null; event = sse.next()) {
                    assertNotEquals("secret", event.data.get("message").getAsString());
                }
            }
        }
    }

    @Test
    public void aPolicyCanSetItsOwnRateLimit() throws Exception {
        try (TestBridge bridge = new TestBridge(FREE + "- id: slow\n  permissions: [\"*\"]\n  rate-limit: {burst: 2, rps: 1}\n")) {
            SignedHttp slow = bridge.client("slow");
            JsonObject limit = slow.get("/auth/check").json().getAsJsonObject("rate_limit");
            assertEquals("{\"burst\":2,\"rps\":1}", limit.toString());
            assertEquals(200, slow.get("/ping").status);
            SignedHttp.Result limited = slow.get("/ping");
            assertEquals(429, limited.status);
            assertNotNull(limited.header("Retry-After"));
            SignedHttp free = bridge.client("free");
            for (int i = 0; i < 20; i++) assertEquals(200, free.get("/ping").status);
        }
    }

    @Test
    public void aPolicyCanLimitTheCommands() throws Exception {
        try (TestBridge bridge = new TestBridge(FREE
                + "- id: some\n  permissions: [\"server.run\"]\n  allowed-commands: [list, /Say, \"minecraft:seed\", \"plugin:home\"]\n"
                + "- id: none\n  permissions: [\"server.run\"]\n  allowed-commands: []\n")) {
            SignedHttp some = bridge.client("some");
            for (String allowed : List.of("list", "/list", "LIST", "minecraft:list", "say hi", "/minecraft:say hi", "seed", "plugin:home a")) {
                assertEquals(200, some.post("/server/run", command(allowed)).status, allowed);
            }
            bridge.executor.executed.clear();
            for (String refused : List.of("op me", "listen", "home", "plugin:list", "other:home", " list", "//list", "list\\u0009x",
                    "execute run list", "bukkit:list", "minecraft:minecraft:list", FakeExecutor.TIMEOUT_COMMAND)) {
                SignedHttp.Result r = some.post("/server/run", command(refused));
                // A command that isn't valid at all is a 400 from before there were allowlists.
                assertTrue(r.status == 403 && r.json().get("reason").getAsString().equals("command_not_allowed") || r.status == 400, refused + ": " + r.body);
            }
            assertEquals(List.of(), bridge.executor.executed);
            assertEquals(403, bridge.client("none").post("/server/run", command("list")).status);
            assertEquals(200, bridge.client("free").post("/server/run", command("op me")).status);
            assertTrue(Files.readString(auditLog(bridge.dir)).contains("params={\"command\":\"op me\"} result=failure:403"));
        }
    }

    private static Path auditLog(Path dir) throws Exception {
        try (var files = Files.list(dir.resolve("logs"))) {
            return files.findFirst().orElseThrow();
        }
    }

    @Test
    public void commandsThatRunOtherCommandsCannotBeListed() {
        for (String wrapper : List.of("execute", "/execute", "minecraft:function", "return", "schedule", "Debug")) {
            assertThrows(IllegalArgumentException.class, () -> AllowedCommands.parse(List.of("list", wrapper)), wrapper);
        }
        assertThrows(IllegalArgumentException.class, () -> AllowedCommands.parse(List.of("say hello")));
        assertThrows(IllegalArgumentException.class, () -> AllowedCommands.parse(List.of("")));
    }

    @Test
    public void aMistakeInALimitIsNotIgnored() throws Exception {
        for (String mistake : List.of("allowed-ips: 127.0.0.1", "allowed-ips: [localhost]", "allowed-ips:", "allowed_ips: [127.0.0.1]",
                "rate-limit: 5", "rate-limit: {burst: 5}", "rate-limit: {burst: 0, rps: 1}", "rate-limit: {burst: 5, rps: 1, x: 1}",
                "allowed-commands: list", "allowed-commands: [execute]", "allowed-commands:", "allow-commands: [list]")) {
            try (TestBridge bridge = new TestBridge(FREE)) {
                SignedHttp client = bridge.client("free");
                bridge.policies(FREE + "  " + mistake + "\n");
                assertFalse(bridge.server.reloadConfig(), mistake);
                assertEquals(200, client.get("/ping").status, "the reload changed something: " + mistake);
            }
            // At startup there is nothing to keep: the tokens get no permissions.
            try (TestBridge bridge = new TestBridge(FREE + "  " + mistake + "\n")) {
                assertEquals(403, bridge.client("free").get("/ping").status, mistake);
                assertTrue(bridge.logged.stream().anyMatch(l -> l.contains("policy 'free'")), mistake + bridge.logged);
            }
        }
    }

    @Test
    public void aTimedOutCommandSaysWhetherItRan() throws Exception {
        try (TestBridge bridge = new TestBridge(FREE)) {
            SignedHttp.Result r = bridge.client("free").post("/server/run", command(FakeExecutor.TIMEOUT_COMMAND));
            assertEquals(504, r.status);
            assertEquals("command_timeout", r.json().get("error").getAsString());
            assertEquals("not_run", r.json().get("reason").getAsString());
        }
    }

    // --- tokens and their pickup links --------------------------------------------------------------

    private static List<BridgeMessage> hb(TestBridge bridge, String... args) {
        return CommonCommandHandler.handle(bridge.server, args);
    }

    @Test
    public void aRemovedTokensNameIsFreeAgain() throws Exception {
        // Regression: the unused pickup link kept the name taken until it expired.
        try (TestBridge bridge = new TestBridge(FREE)) {
            hb(bridge, "token", "create", "bot", "free");
            hb(bridge, "token", "remove", "bot");
            assertEquals(BridgeMessage.header("Token created"), hb(bridge, "token", "create", "bot", "free").get(0));
        }
    }

    @Test
    public void rotatingOrRevokingATokenEndsItsOlderLinks() throws Exception {
        // Regression: a link that had leaked still gave away the new secret after a rotation.
        try (TestBridge bridge = new TestBridge(FREE)) {
            TokenManager.IssueResult first = bridge.tokens.issueForPolicy("bot", "free", 0L, 300);
            hb(bridge, "token", "rotate", "bot");
            assertNull(bridge.tokens.consumePickup(first.pickupId, first.passkey));

            TokenManager.IssueResult second = bridge.tokens.issueForPolicy("other", "free", 0L, 300);
            hb(bridge, "token", "revoke", "other");
            assertNull(bridge.tokens.consumePickup(second.pickupId, second.passkey));
        }
    }

    @Test
    public void expiredTokensAreListedAsSuch() throws Exception {
        try (TestBridge bridge = new TestBridge(FREE)) {
            bridge.tokens.issueForPolicy("bot", "free", 60L, 300);
            assertTrue(hb(bridge, "token", "list").get(1).value().contains("· waiting for its pickup ·"));
            bridge.tokens.listTokens().get("bot").expiry = 1L;
            assertTrue(hb(bridge, "token", "list").get(1).value().contains("· expired ·"), hb(bridge, "token", "list").toString());
        }
    }
}
