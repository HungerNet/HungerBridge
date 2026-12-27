package com.hungerbridge.common;

import com.google.gson.JsonObject;
import com.hungerbridge.common.players.PlayerException;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.players.UserCache;
import com.hungerbridge.common.testing.FakePlayers;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** {@code /players/*} and {@code /server/status}, and what the metrics say when the server doesn't answer. */
public final class PlayerEndpointsTest {

    private static final PlayerId STEVE = new PlayerId("Steve", PlayerQuery.offlineUuid("Steve"));

    private TestBridge bridge;
    private SignedHttp admin;

    @BeforeEach
    void start() throws Exception {
        bridge = new TestBridge("- id: admin\n  permissions: [\"*\"]\n- id: wild\n  permissions: [\"players.*\"]\n");
        admin = bridge.client("admin");
        bridge.executor.playerManager.online.add(STEVE);
    }

    @AfterEach
    void stop() {
        bridge.close();
    }

    private JsonObject post(int status, String path, String body) throws Exception {
        SignedHttp.Result r = admin.post(path, body);
        assertEquals(status, r.status, path + " " + body + " -> " + r.body);
        return r.json();
    }

    private JsonObject info(String player, int status) throws Exception {
        HttpResponse<String> r = admin.client().send(admin.signedGet("/players/info?player=" + player).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, r.statusCode(), r.body());
        return com.google.gson.JsonParser.parseString(r.body()).getAsJsonObject();
    }

    @Test
    public void infoByNameAndUuid() throws Exception {
        for (String player : List.of("Steve", "steve", STEVE.uuid().toString(), STEVE.uuid().toString().toUpperCase())) {
            JsonObject o = info(player, 200);
            assertEquals("Steve", o.get("name").getAsString());
            assertTrue(o.get("online").getAsBoolean());
            assertEquals(64.0, o.get("y").getAsDouble());
            assertTrue(o.get("ban").isJsonNull());
        }
        assertEquals("player_not_found", info("Nobody", 404).get("error").getAsString());
        assertEquals("bad_request", info("", 400).get("error").getAsString());
        assertEquals("bad_request", info("a%20b", 400).get("error").getAsString());
        post(200, "/players/kick", "{\"player\":\"Steve\"}");
        post(200, "/players/whitelist", "{\"action\":\"add\",\"player\":\"Steve\"}");
        JsonObject offline = info("Steve", 200);
        assertFalse(offline.get("online").getAsBoolean());
        assertTrue(offline.get("whitelisted").getAsBoolean());
        assertTrue(offline.has("health") && offline.get("health").isJsonNull());
    }

    @Test
    public void kickAndMessageNeedAnOnlinePlayer() throws Exception {
        assertTrue(post(200, "/players/message", "{\"message\":\"hi §c{\\\"text\\\":1}\",\"player\":\"steve\"}".replace("§", "\\u00a7")).get("changed").getAsBoolean());
        assertEquals("Steve", post(200, "/players/kick", "{\"player\":\"steve\",\"reason\":\"bye\"}").getAsJsonObject("player").get("name").getAsString());
        assertEquals(List.of("Steve: hi §c{\"text\":1}", "Steve kicked: bye"), bridge.executor.playerManager.received);
        assertEquals("player_not_online", post(404, "/players/kick", "{\"player\":\"Steve\"}").get("error").getAsString());
        assertEquals("player_not_online", post(404, "/players/message", "{\"message\":\"x\",\"player\":\"Steve\"}").get("error").getAsString());
        for (String text : List.of("", " ", "x".repeat(257), "a\\u0007")) post(400, "/players/message", "{\"message\":\"" + text + "\",\"player\":\"Steve\"}");
        post(400, "/players/message", "{\"player\":\"Steve\"}");
        post(400, "/players/kick", "{}");
    }

    @Test
    public void banAndPardon() throws Exception {
        long now = Instant.now().getEpochSecond();
        JsonObject ban = post(200, "/players/ban", "{\"duration_seconds\":60,\"player\":\"Steve\",\"reason\":\"spam\"}");
        assertTrue(ban.get("changed").getAsBoolean());
        assertTrue(Math.abs(ban.get("expires").getAsLong() - now - 60) <= 5, ban.toString());
        JsonObject again = post(200, "/players/ban", "{\"player\":\"Steve\"}");
        assertFalse(again.get("changed").getAsBoolean());
        assertEquals(ban.get("expires"), again.get("expires"), "the first ban stays");
        assertEquals("spam", info("Steve", 200).getAsJsonObject("ban").get("reason").getAsString());
        assertTrue(post(200, "/players/pardon", "{\"player\":\"Steve\"}").get("changed").getAsBoolean());
        assertFalse(post(200, "/players/pardon", "{\"player\":\"Steve\"}").get("changed").getAsBoolean());
        assertEquals(0L, post(200, "/players/ban", "{\"player\":\"Alex\",\"uuid\":\"" + UUID.randomUUID() + "\"}").get("expires").getAsLong());
        for (String duration : List.of("0", "-5", "1.5", "\"60\"", "null", "99999999999999999999", "9999999999999")) {
            post(400, "/players/ban", "{\"duration_seconds\":" + duration + ",\"player\":\"Steve\"}");
        }
        post(400, "/players/ban", "{\"player\":\"Steve\",\"uuid\":\"123\"}");
    }

    @Test
    public void theWhitelistHasTwoMethods() throws Exception {
        assertTrue(post(200, "/players/whitelist", "{\"action\":\"add\",\"player\":\"Alex\"}").get("changed").getAsBoolean());
        assertFalse(post(200, "/players/whitelist", "{\"action\":\"add\",\"player\":\"Alex\"}").get("changed").getAsBoolean());
        assertTrue(post(200, "/players/whitelist", "{\"action\":\"on\"}").get("changed").getAsBoolean());
        JsonObject list = admin.get("/players/whitelist").json();
        assertTrue(list.get("enabled").getAsBoolean());
        assertEquals("Alex", list.getAsJsonArray("players").get(0).getAsJsonObject().get("name").getAsString());
        assertTrue(post(200, "/players/whitelist", "{\"action\":\"remove\",\"player\":\"alex\"}").get("changed").getAsBoolean());
        post(400, "/players/whitelist", "{\"action\":\"clear\"}");
        post(400, "/players/whitelist", "{\"action\":\"add\"}");

        SignedHttp.Result wrong = admin.send("DELETE", "/players/whitelist", null, admin.sign("DELETE", "/players/whitelist", ""));
        assertEquals(405, wrong.status);
        assertEquals("GET, POST", wrong.header("Allow"));
    }

    @Test
    public void theWildcardOnlyReads() throws Exception {
        SignedHttp wild = bridge.client("wild");
        assertEquals(200, wild.get("/players/list").status);
        for (String path : List.of("kick", "ban", "pardon", "message", "whitelist")) {
            assertEquals(403, wild.post("/players/" + path, "{\"player\":\"Steve\"}").status, path);
        }
        assertEquals(403, wild.get("/players/whitelist").status);
        assertTrue(bridge.logged.stream().anyMatch(l -> l.contains("'players.*' of policy 'wild' does not include players.ban, players.hidden")), bridge.logged.toString());
    }

    @Test
    public void aServerThatDoesNotAnswerIsNotReportedAsFine() throws Exception {
        bridge.executor.playerManager.timeout = new ServerTimeoutException(5000, false);
        JsonObject kick = post(504, "/players/kick", "{\"player\":\"Steve\"}");
        assertEquals("server_timeout", kick.get("error").getAsString());
        assertEquals("not_run", kick.get("reason").getAsString());

        bridge.executor.performance = CommandExecutor.Performance.UNAVAILABLE;
        bridge.executor.players = null;
        bridge.executor.chunks = null;
        bridge.executor.weather = null;
        assertEquals(-1, admin.get("/players/list").json().get("count").getAsInt());
        assertEquals("unknown", admin.get("/world/weather").json().get("weather").getAsString());
        JsonObject chunks = admin.get("/world/chunks").json();
        for (String key : List.of("total", "world", "world_nether", "world_the_end")) assertEquals(-1, chunks.get(key).getAsInt(), key);
        JsonObject status = admin.get("/server/status").json();
        assertEquals(-1.0, status.get("tps").getAsDouble());
        assertEquals(-1, status.get("players_online").getAsInt());
    }

    @Test
    public void otherWorldsAreListedAndCounted() throws Exception {
        // Regression: they were part of the total only.
        bridge.executor.entities = Map.of("world", 10, "mod:moon", 5, "total", 3, "broken", -1);
        JsonObject o = admin.get("/world/entities").json();
        assertEquals(18, o.get("total").getAsInt());
        assertEquals(5, o.get("mod:moon").getAsInt());
        assertEquals(-1, o.get("broken").getAsInt());
        assertEquals(0, o.get("world_nether").getAsInt());
    }

    @Test
    public void statusIsTheSameAsTheSingleEndpoints() throws Exception {
        bridge.executor.players = List.of("a", "b", "c");
        JsonObject status = admin.get("/server/status").json();
        JsonObject tps = admin.get("/world/tps").json();
        for (String key : List.of("tps", "tps_1m", "tps_5m", "tps_15m")) assertEquals(tps.get(key), status.get(key));
        assertEquals(1.25, status.get("mspt").getAsDouble());
        assertEquals(3, status.get("players_online").getAsInt());
        assertEquals("[\"a\",\"b\"]", status.get("players").toString(), "capped by players.max-list");
        assertTrue(status.get("heap_used_bytes").getAsLong() > 0);
    }

    @Test
    public void namesThatDifferInCaseArePlayersOfTheirOwn() throws Exception {
        // Regression: on a server in offline mode, whoever joined as "steve" could have Steve kicked or banned instead.
        FakePlayers players = bridge.executor.playerManager;
        PlayerId lower = new PlayerId("steve", PlayerQuery.offlineUuid("steve"));
        players.online.clear();
        players.online.addAll(List.of(STEVE, lower));
        assertEquals("steve", post(200, "/players/kick", "{\"player\":\"steve\"}").getAsJsonObject("player").get("name").getAsString());
        assertEquals(List.of(STEVE), players.online);

        post(200, "/players/whitelist", "{\"action\":\"add\",\"player\":\"steve\",\"uuid\":\"" + lower.uuid() + "\"}");
        JsonObject ban = post(200, "/players/ban", "{\"player\":\"steve\"}");
        assertEquals(lower.uuid().toString(), ban.getAsJsonObject("player").get("uuid").getAsString(), "listed exactly, while Steve is online");
        assertEquals(List.of(STEVE), players.online);
        assertEquals("Steve", post(200, "/players/message", "{\"player\":\"STEVE\",\"message\":\"hi\"}").getAsJsonObject("player").get("name").getAsString(),
                "any case will do if there is only one");

        // Steve is known, but offline: a message for him, maybe a login code, is not for steve.
        post(200, "/players/whitelist", "{\"action\":\"add\",\"player\":\"Steve\"}");
        players.online.clear();
        players.online.add(lower);
        players.received.clear();
        assertEquals("player_not_online", post(404, "/players/message", "{\"player\":\"Steve\",\"message\":\"hi\"}").get("error").getAsString());
        assertEquals("player_not_online", post(404, "/players/kick", "{\"player\":\"Steve\"}").get("error").getAsString());
        assertEquals(List.of(), players.received);
        assertEquals("steve", post(200, "/players/message", "{\"player\":\"STEVE\",\"message\":\"hi\"}").getAsJsonObject("player").get("name").getAsString());
    }

    @Test
    public void aUserCacheThatIsBeingWrittenIsReadAgain() throws Exception {
        // Regression: for that moment the server knew nobody, so in offline mode a ban of "alex" went to a new player instead of Alex.
        Path file = Files.createTempFile("usercache", ".json");
        Files.writeString(file, "[{\"name\":\"Al");
        CompletableFuture<List<PlayerId>> read = CompletableFuture.supplyAsync(() -> UserCache.read(file));
        Thread.sleep(20);
        Files.writeString(file, "[{\"name\":\"Alex\",\"uuid\":\"" + UUID.randomUUID() + "\",\"expiresOn\":\"2026-01-01 10:00:00 +0000\"}]");
        assertEquals("Alex", read.get(5, TimeUnit.SECONDS).get(0).name());
        Files.writeString(file, "damaged");
        assertEquals(List.of(), UserCache.read(file));
    }

    @Test
    public void theNewestUserCacheEntryWins() throws Exception {
        Path file = Files.createTempFile("usercache", ".json");
        UUID old = UUID.randomUUID();
        UUID current = UUID.randomUUID();
        Files.writeString(file, "[{\"name\":\"Alex\",\"uuid\":\"" + old + "\",\"expiresOn\":\"2025-01-01 10:00:00 +0000\"},"
                + "{\"name\":\"alex\",\"uuid\":\"" + current + "\",\"expiresOn\":\"2026-01-01 10:00:00 +0000\"}]");
        List<PlayerId> cache = UserCache.read(file);
        assertEquals(current, PlayerQuery.parse("ALEX", null).resolve(cache, false, false).uuid());
        assertEquals("Alex", PlayerQuery.parse(old.toString(), null).resolve(cache, false, false).name());
        PlayerQuery alex = PlayerQuery.parse("Alex", null);
        assertEquals(current, alex.resolve(cache, false, false).uuid(), "Alex is the name's former holder");
        assertEquals(old, alex.resolve(cache, false, true).uuid(), "in offline mode they are two players");
        assertThrows(PlayerException.class, () -> alex.resolve(List.of(), true, false), "in online mode an unknown name is not guessed");
        assertEquals(PlayerQuery.offlineUuid("Alex"), alex.resolve(List.of(), true, true).uuid());
        assertEquals("5627dd98-e6be-3c21-b8a8-e92344183641", PlayerQuery.offlineUuid("Steve").toString());
    }
}
