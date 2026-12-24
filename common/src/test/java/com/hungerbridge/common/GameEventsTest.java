package com.hungerbridge.common;

import com.hungerbridge.common.events.GameEvents;
import com.hungerbridge.common.events.GameEvents.LeaveReason;
import com.hungerbridge.common.events.TpsWatcher;
import com.hungerbridge.common.players.PlayerId;
import com.hungerbridge.common.players.PlayerQuery;
import com.hungerbridge.common.testing.SignedHttp;
import com.hungerbridge.common.testing.TestBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;

public final class GameEventsTest {

    private static final PlayerId STEVE = new PlayerId("Steve", PlayerQuery.offlineUuid("Steve"));

    private final GameEvents events = GameEvents.get();
    private TestBridge bridge;

    @BeforeEach
    void start() throws Exception {
        bridge = new TestBridge("- id: admin\n  permissions: [\"*\"]\n- id: reader\n  permissions: [\"events.read\"]\n"
                + "- id: chat\n  permissions: [\"events.read\", \"events.chat\"]\n- id: other\n  permissions: [\"server.*\"]\n");
    }

    @AfterEach
    void stop() {
        bridge.close();
    }

    private static BridgeServerIntegrationTest.SseReader open(SignedHttp client, String query, String lastId) throws Exception {
        return BridgeServerIntegrationTest.SseReader.open(client, "/server/events" + query, lastId);
    }

    private static int status(SignedHttp client, String query) throws Exception {
        return client.client().send(client.signedGet("/server/events" + query).build(), HttpResponse.BodyHandlers.ofInputStream()).statusCode();
    }

    @Test
    public void eventsArriveWithTheirFieldsAndCanBeResumed() throws Exception {
        SignedHttp admin = bridge.client("admin");
        String lastId;
        try (var sse = open(admin, "?types=player_join,player_leave,player_death", null)) {
            assertEquals("ready", sse.next().event);
            events.playerJoin(STEVE, 1);
            events.playerChat(STEVE, "not asked for");
            events.playerDeath(STEVE, "Steve fell", null);
            var join = sse.next();
            assertEquals("player_join", join.event);
            assertEquals("Steve", join.data.getAsJsonObject("player").get("name").getAsString());
            assertEquals(1, join.data.get("online").getAsInt());
            assertEquals(join.id, events.epoch() + "." + join.data.get("seq").getAsLong());
            var death = sse.next();
            assertEquals("Steve fell", death.data.get("message").getAsString());
            assertTrue(death.data.get("killer").isJsonNull());
            lastId = death.id;
        }
        events.playerLeave(STEVE, 0, LeaveReason.TIMEOUT);
        try (var sse = open(admin, "?types=player_leave", lastId)) {
            assertEquals("timeout", sse.next().data.get("reason").getAsString());
            var ready = sse.next();
            assertEquals("ready", ready.event);
            assertEquals(1, ready.data.get("replayed").getAsInt());
            assertFalse(ready.data.get("gap").getAsBoolean());
        }
    }

    @Test
    public void chatAndAuditEventsNeedTheirOwnPermission() throws Exception {
        SignedHttp reader = bridge.client("reader");
        assertEquals(403, status(reader, "?types=player_chat"));
        assertEquals(403, status(reader, "?types=player_join,command_executed"));
        assertEquals(403, status(bridge.client("chat"), "?types=player_action"));
        assertEquals(403, status(bridge.client("other"), ""));
        assertEquals(400, status(reader, "?types=player_joined"));
        assertEquals(400, status(reader, "?types="));
        assertEquals(400, status(reader, "?history=-1"));
        events.playerChat(STEVE, "private");
        events.commandExecuted("someone", "op me");
        events.playerJoin(STEVE, 2);
        try (var sse = open(reader, "?history=3", null)) {
            assertEquals("player_join", sse.next().event);
            assertEquals(1, sse.next().data.get("replayed").getAsInt(), "only what the token may see is counted");
        }
        try (var sse = open(bridge.client("chat"), "?history=3", null)) {
            assertEquals("private", sse.next().data.get("message").getAsString());
        }
    }

    @Test
    public void losingAPermissionTakesEffectWhileStreaming() throws Exception {
        try (var sse = open(bridge.client("chat"), "", null)) {
            sse.next();
            bridge.policies("- id: chat\n  permissions: [\"events.read\"]\n");
            assertTrue(bridge.server.reloadConfig());
            events.playerChat(STEVE, "private");
            events.playerJoin(STEVE, 3);
            assertEquals("player_join", sse.next().event);
        }
    }

    @Test
    public void whatTokensDoIsAnEvent() throws Exception {
        SignedHttp admin = bridge.client("admin");
        bridge.executor.playerManager.online.add(STEVE);
        try (var sse = open(admin, "?types=command_executed,player_action", null)) {
            sse.next();
            admin.post("/server/run", "{\"command\":\"say passkey=abc\"}");
            admin.post("/players/kick", "{\"player\":\"Steve\"}");
            admin.post("/players/whitelist", "{\"action\":\"off\"}");
            var run = sse.next();
            assertEquals("command_executed", run.event);
            assertFalse(run.data.get("command").getAsString().contains("abc"), run.data.toString());
            var kick = sse.next();
            assertEquals("kick", kick.data.get("action").getAsString());
            assertEquals("Steve", kick.data.getAsJsonObject("player").get("name").getAsString());
            assertTrue(sse.next().data.get("player").isJsonNull());
        }
    }

    @Test
    public void clientsSeeTheServerStop() throws Exception {
        List<String> seen = new ArrayList<>();
        try (var sse = open(bridge.client("reader"), "", null)) {
            sse.next();
            bridge.server.minecraftStopping();
            bridge.server.stop();
            try {
                for (var event = sse.next(); event != null; event = sse.next()) seen.add(event.event);
            } catch (ExecutionException closed) {
                // the connection ended without a last chunk
            }
        }
        assertEquals(List.of("server_stopping"), seen);
    }

    @Test
    public void tpsAlertsNeedThreeSamplesAndRecoverAboveTheThreshold() {
        TpsWatcher watcher = new TpsWatcher();
        long before = events.lastSeq();
        double[] quiet = {-1, -1, -1, -1, 20, 14, 14, 20, 14, 14};
        for (double tps : quiet) watcher.sample(tps, 15);
        assertEquals(before, events.lastSeq());
        watcher.sample(14, 15);
        assertEquals(before + 1, events.lastSeq(), "degraded");
        for (double tps : new double[] {14, 14, 14, 15.5, 15.5, 15.5, 16, 16, 15.5}) watcher.sample(tps, 15);
        assertEquals(before + 1, events.lastSeq());
        for (int i = 0; i < 3; i++) watcher.sample(16, 15);
        assertEquals(before + 2, events.lastSeq(), "recovered");
        for (int i = 0; i < 3; i++) watcher.sample(-1, 15);
        assertEquals(before + 3, events.lastSeq(), "a server that no longer answers");
        for (int i = 0; i < 10; i++) watcher.sample(1, 0);
        assertEquals(before + 3, events.lastSeq(), "0 turns it off");
    }

    @Test
    public void minecraftsDisconnectTextsTellWhyAPlayerLeft() {
        assertEquals(LeaveReason.QUIT, LeaveReason.of("disconnect.endOfStream"));
        assertEquals(LeaveReason.TIMEOUT, LeaveReason.of("disconnect.timeout"));
        assertEquals(LeaveReason.KICK, LeaveReason.of("multiplayer.disconnect.kicked"));
        assertEquals(LeaveReason.KICK, LeaveReason.of(null));
        assertEquals(LeaveReason.BAN, LeaveReason.of("multiplayer.disconnect.banned.reason"));
        assertEquals(LeaveReason.UNKNOWN, LeaveReason.of("disconnect.genericReason"));
    }
}
