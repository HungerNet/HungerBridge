package com.hungerbridge.common;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public final class ServerTaskTest {

    @Test
    public void whatTimedOutBeforeItStartedNeverRuns() {
        // Regression: a stalled server ran commands later whose callers had been told they failed.
        AtomicInteger runs = new AtomicInteger();
        ServerTask<Integer> task = new ServerTask<>(runs::incrementAndGet);
        ServerTimeoutException e = assertThrows(ServerTimeoutException.class, () -> task.await(20));
        assertEquals("not_run", e.reason());
        task.run(); // the server thread gets to it after all
        assertEquals(0, runs.get());
    }

    @Test
    public void whatIsRunningIsReportedAsSuch() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ServerTask<String> task = new ServerTask<>(() -> {
            started.countDown();
            finish.await();
            return "done";
        });
        Thread server = new Thread(task);
        server.start();
        started.await();
        assertEquals("still_running", assertThrows(ServerTimeoutException.class, () -> task.await(20)).reason());
        finish.countDown();
        assertEquals("done", task.await(5_000));
        server.join();
    }

    @Test
    public void failuresReachTheCaller() {
        ServerTask<String> task = new ServerTask<>(() -> {
            throw new IllegalArgumentException("boom");
        });
        task.run();
        assertEquals("boom", assertThrows(ExecutionException.class, () -> task.await(100)).getCause().getMessage());
        assertEquals("fallback", task.awaitOr("fallback", 100));

        ServerTask<String> failed = new ServerTask<>(() -> "never");
        failed.fail(new IllegalStateException("the player left"));
        assertThrows(ExecutionException.class, () -> failed.await(100));
    }

    @Test
    public void aStoppingServerRunsNothingMore() {
        AtomicInteger runs = new AtomicInteger();
        ServerTask<Integer> task = new ServerTask<>(runs::incrementAndGet);
        task.refuse();
        ServerTimeoutException e = assertThrows(ServerTimeoutException.class, () -> task.await(5_000));
        assertEquals("not_run", e.reason());
        assertEquals("The server is stopping, so it was not run", e.getMessage());
        assertEquals(-1, task.awaitOr(-1, 5_000));
        task.run();
        assertEquals(0, runs.get());
    }
}
