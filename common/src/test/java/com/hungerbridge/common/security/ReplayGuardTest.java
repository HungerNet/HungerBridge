package com.hungerbridge.common.security;

import com.hungerbridge.common.security.TokenManager.VerifyResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Requests count once, whatever the server's clock does. */
public final class ReplayGuardTest {

    @TempDir
    Path dir;

    /** What the server's clock shows, in epoch seconds. */
    private long clock = 1_800_000_000L;
    /** The seconds that really passed. */
    private long time;
    private ReplayGuard guard;

    private void restart() {
        guard = new ReplayGuard(dir, null, () -> clock, () -> TimeUnit.SECONDS.toNanos(time));
    }

    private void pass(long seconds) {
        clock += seconds;
        time += seconds;
    }

    private boolean accepts(String nonce, long timestamp) {
        return guard.inWindow(timestamp, 0L) && guard.claim("token", nonce, timestamp, 0L) == VerifyResult.OK;
    }

    /** For example by a wrong hardware clock or a forged time server, until somebody corrects it. */
    @Test
    public void aClockThatIsAheadForAWhileDoesNotMakeARequestValidAgain() {
        restart();
        int count = 0;
        for (boolean restarted : new boolean[] {false, true}) {
            for (long ahead : new long[] {600L, 86_400L}) {
                for (long difference : new long[] {-200L, 0L, 299L}) {
                    String nonce = "n" + count++;
                    long signed = clock + difference;
                    assertTrue(accepts(nonce, signed));

                    clock += ahead;
                    if (restarted) restart();
                    guard.sweep();
                    pass(60L);
                    assertFalse(guard.inWindow(signed, 0L));
                    guard.sweep();

                    clock -= ahead;
                    assertTrue(guard.inWindow(signed, 0L));
                    assertFalse(accepts(nonce, signed), "restarted=" + restarted + " ahead=" + ahead + " difference=" + difference);
                }
            }
        }
    }

    /** A wider window doesn't reach back to forgotten nonces. That must not last until a wrong time has come. */
    @Test
    public void aClockThatIsAheadAtTheStartDoesNotRefuseEverybodyForLong() {
        restart();
        clock += 7200L;
        guard.setAllowedSkewSeconds(900L);
        assertFalse(guard.inWindow(clock - 301L, 0L));
        clock -= 7200L;
        assertFalse(guard.inWindow(clock, 0L));
        pass(900L);
        guard.sweep();
        assertFalse(guard.inWindow(clock, 0L));
        pass(1L);
        guard.sweep();
        assertTrue(guard.inWindow(clock, 0L));
        assertTrue(guard.inWindow(clock - 900L, 0L));
        assertFalse(guard.inWindow(clock - 901L, 0L));
    }

    @Test
    public void aNonceIsForgottenWhenItsRequestIsTooOld() throws Exception {
        restart();
        long start = clock;
        assertTrue(accepts("on-time", start));
        assertTrue(accepts("ahead", start + 300L));
        pass(300L);
        assertFalse(guard.sweep());
        pass(1L);
        assertTrue(guard.sweep());
        assertFalse(guard.isUsed("token", "on-time"));
        assertTrue(guard.isUsed("token", "ahead"));
        assertEquals("{\"token:ahead\":" + (start + 600L) + "}", Files.readString(dir.resolve("sessions.json")));
        assertEquals("", Files.readString(dir.resolve("sessions.journal")));

        restart();
        assertTrue(guard.isUsed("token", "ahead"));
        pass(601L);
        assertTrue(guard.sweep());
        assertFalse(guard.isUsed("token", "ahead"));
        assertEquals("{}", Files.readString(dir.resolve("sessions.json")));
    }

    private VerifyResult claim(String token, String nonce) {
        return guard.claim(token, nonce, clock, 0L);
    }

    /** Without a rate limit, a token could fill the memory and the disk. */
    @Test
    public void aFloodIsRefusedAndForgetsNothing() throws Exception {
        guard = new ReplayGuard(dir, null, () -> clock, () -> TimeUnit.SECONDS.toNanos(time), 100);
        assertEquals(VerifyResult.OK, claim("admin", "captured"));
        int accepted = 0;
        for (int i = 0; i < 1000; i++) if (claim("flood", "n" + i) == VerifyResult.OK) accepted++;
        assertEquals(99, accepted);
        assertEquals(100, guard.size());
        assertEquals(100, Files.readAllLines(dir.resolve("sessions.journal")).size());

        // nothing is valid again, of nobody
        assertEquals(VerifyResult.NONCE_REPLAY, claim("admin", "captured"));
        assertEquals(VerifyResult.NONCE_REPLAY, claim("flood", "n0"));
        assertEquals(VerifyResult.TOO_MANY, claim("flood", "new"));
        assertFalse(guard.isUsed("flood", "new"));

        // the others go on working, but not without a limit either
        for (int i = 0; i < 49; i++) assertEquals(VerifyResult.OK, claim("admin", "n" + i));
        assertEquals(VerifyResult.TOO_MANY, claim("admin", "new"));
        for (int token = 0; token < 200; token++) for (int i = 0; i < 100; i++) claim("t" + token, "n" + i);
        assertTrue(guard.size() <= 1000, guard.size() + " nonces");
        assertEquals(guard.size(), Files.readAllLines(dir.resolve("sessions.journal")).size());

        // a restart changes nothing
        int before = guard.size();
        guard = new ReplayGuard(dir, null, () -> clock, () -> TimeUnit.SECONDS.toNanos(time), 100);
        assertEquals(before, guard.size());
        assertEquals(VerifyResult.TOO_MANY, claim("flood", "new"));
        assertEquals(VerifyResult.NONCE_REPLAY, claim("admin", "captured"));

        // and there is room again once they are too old
        pass(601L);
        assertTrue(guard.sweep());
        assertEquals(0, guard.size());
        for (int i = 0; i < 100; i++) assertEquals(VerifyResult.OK, claim("admin", "later" + i));
        assertEquals(VerifyResult.OK, claim("flood", "later"), "it has its whole share again");
    }

    @Test
    public void theRoomDependsOnTheMemory() {
        assertEquals(50_000, ReplayGuard.maxNonces(64L << 20));
        assertEquals(131_072, ReplayGuard.maxNonces(256L << 20));
        assertEquals(1_000_000, ReplayGuard.maxNonces(Long.MAX_VALUE));
    }
}
