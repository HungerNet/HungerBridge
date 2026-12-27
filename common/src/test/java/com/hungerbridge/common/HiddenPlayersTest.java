package com.hungerbridge.common;

import com.google.gson.JsonObject;
import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.security.HiddenPlayers;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Players who are hidden from the API, and the nodes that grant a part of an endpoint. */
public final class HiddenPlayersTest {

    private static final String POLICIES = """
            - id: public
              permissions: ["players.*", "players.whitelist", "server.status", "events.read"]
            - id: admin
              permissions: ["*"]
            - id: basic
              permissions: ["server.status.basic", "players.info.basic", "players.whitelist.read"]
            """;
    private static final PlayerId STEVE = player("Steve");
    private static final PlayerId ALEX = player("Alex");

    private static PlayerId player(String name) {
        return new PlayerId(name, PlayerQuery.offlineUuid(name));
    }

    private static TestBridge bridge() throws Exception {
        TestBridge bridge = new TestBridge(POLICIES);
        bridge.executor.players = List.of("Steve", "Alex");
        bridge.executor.playerManager.online.addAll(List.of(STEVE, ALEX));
        return bridge;
    }

    private static String get(SignedHttp client, String path, String field) throws Exception {
        SignedHttp.Result r = new SignedHttpGet(client).get(path);
        assertEquals(200, r.status, r.body);
        return r.json().get(field).toString();
    }

    /** With a signed query. */
    private record SignedHttpGet(SignedHttp client) {
        SignedHttp.Result get(String path) throws Exception {
            if (!path.contains("?")) return client.get(path);
            HttpResponse<String> r = client.client().send(client.signedGet(path).build(), HttpResponse.BodyHandlers.ofString());
            java.lang.reflect.Constructor<SignedHttp.Result> c = SignedHttp.Result.class.getDeclaredConstructor(HttpResponse.class);
            c.setAccessible(true);
            return c.newInstance(r);
        }
    }

    @Test
    public void aHiddenPlayerIsNotNamed() throws Exception {
        try (TestBridge bridge = bridge()) {
            SignedHttp all = bridge.client("public");
            SignedHttp admin = bridge.client("admin");
            assertEquals(403, all.get("/players/hidden").status);
            assertEquals(403, all.post("/players/hidden", "{\"hidden\":true,\"player\":\"Steve\"}").status);
            assertTrue(admin.post("/players/whitelist", "{\"action\":\"add\",\"player\":\"Steve\"}").json().get("changed").getAsBoolean());

            JsonObject hidden = admin.post("/players/hidden", "{\"hidden\":true,\"player\":\"steve\"}").json();
            assertTrue(hidden.get("changed").getAsBoolean());
            assertEquals("Steve", hidden.getAsJsonObject("player").get("name").getAsString());
            assertFalse(admin.post("/players/hidden", "{\"hidden\":true,\"player\":\"Steve\"}").json().get("changed").getAsBoolean());

            assertEquals("[\"Alex\"]", get(all, "/players/list", "players"));
            assertEquals("2", get(all, "/players/list", "count"));
            assertEquals("[\"Alex\"]", get(all, "/server/status", "players"));
            assertEquals("[]", get(all, "/players/whitelist", "players"));
            // The same answer as for a player who doesn't exist.
            String steve = new SignedHttpGet(all).get("/players/info?player=Steve").body;
            assertEquals(new SignedHttpGet(all).get("/players/info?player=Nobody").body.replace("Nobody", "Steve"), steve);
            assertEquals(404, new SignedHttpGet(all).get("/players/info?player=" + STEVE.uuid()).status);

            assertEquals("[\"Steve\",\"Alex\"]", get(admin, "/players/list", "players"));
            assertEquals("\"Steve\"", get(admin, "/players/info?player=Steve", "name"));
            assertEquals("[" + STEVE.toJson() + "]", get(admin, "/players/hidden", "players"));

            assertTrue(new HiddenPlayers(bridge.dir, null).contains(STEVE.uuid()), "not after a restart");
            assertTrue(admin.post("/players/hidden", "{\"hidden\":false,\"player\":\"Steve\"}").json().get("changed").getAsBoolean());
            assertEquals("[\"Steve\",\"Alex\"]", get(all, "/players/list", "players"));
        }
    }

    @Test
    public void whoeverHasAUuidCanBeHiddenBeforeTheyJoin() throws Exception {
        try (TestBridge bridge = bridge()) {
            SignedHttp admin = bridge.client("admin");
            UUID uuid = UUID.randomUUID();
            assertEquals(404, admin.post("/players/hidden", "{\"hidden\":true,\"player\":\"Newcomer\"}").status);
            assertEquals(400, admin.post("/players/hidden", "{\"player\":\"Steve\"}").status);
            assertTrue(admin.post("/players/hidden", "{\"hidden\":true,\"player\":\"Newcomer\",\"uuid\":\"" + uuid + "\"}").json().get("changed").getAsBoolean());
            assertTrue(admin.post("/players/hidden", "{\"hidden\":false,\"player\":\"" + uuid + "\"}").json().get("changed").getAsBoolean());
        }
    }

    @Test
    public void eventsAboutHiddenPlayersAreLeftOut() throws Exception {
        try (TestBridge bridge = bridge()) {
            SignedHttp admin = bridge.client("admin");
            admin.post("/players/hidden", "{\"hidden\":true,\"player\":\"Steve\"}");
            SignedHttp all = bridge.client("public");
            HttpResponse<java.io.InputStream> stream = all.client().send(all.signedGet("/server/events?types=player_join,player_death").build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            try (BufferedReader in = new BufferedReader(new InputStreamReader(stream.body()))) {
                while (!in.readLine().startsWith("event: ready")) { }
                GameEvents.get().playerJoin(STEVE, 1);
                GameEvents.get().playerDeath(ALEX, "Alex was slain by Steve", STEVE);
                GameEvents.get().playerDeath(STEVE, "Steve fell", null);
                GameEvents.get().playerJoin(ALEX, 2);
                String line;
                while (!(line = in.readLine()).contains("\"player\"")) { }
                assertTrue(line.contains("Alex") && line.contains("player_join"), line);
            }
        }
    }

    @Test
    public void aPartOfAnEndpointCanBeGranted() throws Exception {
        try (TestBridge bridge = bridge()) {
            SignedHttp basic = bridge.client("basic");
            assertEquals("null", get(basic, "/server/status", "players"));
            assertEquals("2", get(basic, "/server/status", "players_online"));
            assertEquals("null", get(basic, "/players/info?player=Alex", "x"));
            assertEquals("null", get(basic, "/players/info?player=Alex", "world"));
            assertEquals("20.0", get(basic, "/players/info?player=Alex", "health"));
            assertEquals("[]", get(basic, "/players/whitelist", "players"));
            assertEquals(403, basic.post("/players/whitelist", "{\"action\":\"on\"}").status);
            // The whole one includes it, as before.
            SignedHttp all = bridge.client("public");
            assertEquals("1.5", get(all, "/players/info?player=Alex", "x"));
            assertEquals("[]", get(all, "/players/whitelist", "players"));
        }
    }
}
