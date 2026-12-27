package com.hungerbridge.common.security;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** What happens to tokens over time: links that nobody uses, secrets that overlap, usage. */
public final class TokenUpkeepTest {

    private final Path dir;
    private final AtomicLong now = new AtomicLong(Instant.now().getEpochSecond());

    public TokenUpkeepTest() throws Exception {
        dir = Files.createTempDirectory("hb-upkeep");
    }

    private TokenManager manager() {
        return new TokenManager(dir, null, now::get);
    }

    private static boolean works(TokenManager tm, String id, String secret) {
        String time = Long.toString(Instant.now().getEpochSecond());
        String nonce = java.util.UUID.randomUUID().toString();
        String signature = RequestSigning.hmacHex(RequestSigning.hexToBytes(secret), "x");
        return tm.verifySignature(id, time, nonce, signature, "x", 0L) == TokenManager.VerifyResult.OK;
    }

    @Test
    public void aTokenGoesWithTheLinkThatNobodyUsed() {
        TokenManager tm = manager();
        TokenManager.IssueResult first = tm.issueForPolicy("bot", "default", 0L, 300);
        assertNull(tm.issueForPolicy("bot", "default", 0L, 300), "its link still works");
        now.addAndGet(301);
        assertNull(tm.consumePickup(first.pickupId, first.passkey));
        // Regression: the token stayed, so its id was taken for good.
        TokenManager.IssueResult second = tm.issueForPolicy("bot", "default", 0L, 300);
        assertNotNull(second);
        assertNotNull(tm.consumePickup(second.pickupId, second.passkey));
        now.addAndGet(301);
        assertNull(tm.issueForPolicy("bot", "default", 0L, 300), "a token in use was replaced");
        tm.shutdown();
    }

    @Test
    public void unusedTokensAlsoGoAfterARestart() {
        TokenManager tm = manager();
        tm.issueForPolicy("unused", "default", 0L, 300);
        tm.createToken("without-a-link", List.of("server.ping"));
        tm.shutdown();
        now.addAndGet(301);
        TokenManager again = manager();
        assertEquals(java.util.Set.of("without-a-link"), again.listTokens().keySet());
        again.shutdown();
    }

    @Test
    public void aTokenInUseStaysWhenALinkForANewSecretExpires() {
        TokenManager tm = manager();
        TokenManager.IssueResult issued = tm.issueForPolicy("bot", "default", 0L, 300);
        tm.consumePickup(issued.pickupId, issued.passkey);
        assertNotNull(tm.rotateTokenWithPickup("bot", 300));
        now.addAndGet(301);
        assertNull(tm.issueForPolicy("bot", "default", 0L, 300));
        assertNotNull(tm.rotateTokenWithPickup("bot", 300));

        // One that nobody ever had is still nobody's after a rotation.
        tm.issueForPolicy("other", "default", 0L, 300);
        tm.rotateTokenWithPickup("other", 300);
        now.addAndGet(301);
        assertNotNull(tm.issueForPolicy("other", "default", 0L, 300));
        tm.shutdown();
    }

    @Test
    public void tokensFromBeforeThisVersionStay() throws Exception {
        Files.createDirectories(dir.resolve("storage"));
        Files.writeString(dir.resolve("storage/tokens.json"), "{\"old\":{\"id\":\"old\",\"salt\":\"00112233445566778899aabbccddeeff\",\"revoked\":false,\"policyId\":\"default\",\"createdAt\":1,\"expiry\":0}}");
        TokenManager tm = manager();
        assertTrue(tm.listTokens().containsKey("old"));
        tm.shutdown();
    }

    @Test
    public void bothSecretsWorkDuringTheOverlap() throws Exception {
        TokenManager tm = manager();
        TokenManager.Token token = tm.createToken("issuer", List.of("tokens.create", "server.ping"));
        String old = RequestSigning.bytesToHex(tm.deriveTokenKey(token.id, token.salt));
        String oldSalt = token.salt;
        TokenManager.Token child = tm.mint("issuer", oldSalt, List.of("*"), List.of("server.ping"), null, null);

        tm.rotateAs("issuer", oldSalt, "issuer", 600L);
        String next = RequestSigning.bytesToHex(tm.deriveTokenKey(token.id, token.salt));
        assertTrue(works(tm, "issuer", old) && works(tm, "issuer", next));
        assertTrue(tm.isUsable("issuer", oldSalt), "a stream ended");
        assertFalse(child.revoked);

        // The answer got lost: the previous secret gets another one, but doesn't work any longer for it.
        long until = token.previousUntil;
        tm.rotateAs("issuer", oldSalt, "issuer", 6000L);
        assertTrue(works(tm, "issuer", old));
        assertFalse(works(tm, "issuer", next));
        assertEquals(until, token.previousUntil);

        token.previousUntil = Instant.now().getEpochSecond();
        assertFalse(works(tm, "issuer", old));
        assertFalse(tm.isUsable("issuer", oldSalt));

        // Without an overlap everything ends at once, as before.
        String salt = token.salt;
        tm.rotateAs("issuer", salt, "issuer", 600L);
        tm.rotateToken("issuer");
        assertFalse(tm.isUsable("issuer", salt));
        assertTrue(child.revoked);
        tm.shutdown();
    }

    @Test
    public void usageSurvivesARestartAndEndsWithTheToken() {
        TokenManager tm = manager();
        tm.createToken("bot", List.of("server.ping"));
        assertEquals(TokenUsage.Entry.NONE, tm.usage("bot"));
        tm.used("bot", true);
        tm.used("bot", true);
        tm.used("bot", false);
        tm.shutdown();
        TokenManager again = manager();
        assertEquals(2, again.usage("bot").requests());
        assertEquals(1, again.usage("bot").limited());
        assertTrue(again.usage("bot").lastUsed() > 0L);
        again.removeToken("bot");
        again.createToken("bot", List.of("server.ping"));
        assertEquals(TokenUsage.Entry.NONE, again.usage("bot"));
        again.shutdown();
    }
}
