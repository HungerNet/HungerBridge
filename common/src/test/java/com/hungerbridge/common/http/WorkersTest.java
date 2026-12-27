package com.hungerbridge.common.http;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The time limit of a request. */
public final class WorkersTest {

    private static long later(long seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    /** Runs {@code work} on a worker and returns whether it is interrupted {@code seconds} after it began. */
    private static boolean interrupted(long seconds, Runnable work) throws Exception {
        Workers workers = new Workers();
        try {
            CountDownLatch started = new CountDownLatch(1);
            SynchronousQueue<Boolean> result = new SynchronousQueue<>();
            CountDownLatch checked = new CountDownLatch(1);
            workers.execute(() -> {
                work.run();
                started.countDown();
                boolean interrupted = false;
                try {
                    checked.await();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
                try {
                    result.put(interrupted);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            });
            started.await();
            workers.endStuckRequests(later(seconds));
            Thread.sleep(50);
            checked.countDown();
            Boolean answer = result.poll(5, TimeUnit.SECONDS);
            assertNotNull(answer);

            AtomicInteger clean = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(4);
            for (int i = 0; i < 4; i++) {
                workers.execute(() -> {
                    if (!Thread.currentThread().isInterrupted()) clean.incrementAndGet();
                    done.countDown();
                });
            }
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(4, clean.get(), "the next request of a thread starts afresh");
            return answer;
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    public void onlyWhatTakesLongerThanAMinuteIsEnded() throws Exception {
        assertFalse(interrupted(59, () -> {}));
        assertTrue(interrupted(61, () -> {}));
        assertFalse(interrupted(100_000, () -> Workers.limitTime(false)), "a stream");
        assertTrue(interrupted(61, () -> {
            Workers.limitTime(false);
            Workers.limitTime(true);
        }), "the end of a stream");
    }

    @Test
    public void aFullBucketIsLikeANewOne() {
        HttpUtil.TokenBucket bucket = new HttpUtil.TokenBucket(2, 1);
        assertTrue(bucket.isFull(later(0)));
        assertEquals(0L, bucket.tryConsume().waitSeconds());
        assertEquals(0L, bucket.tryConsume().waitSeconds());
        assertEquals(1L, bucket.tryConsume().waitSeconds());
        // Regression: they were forgotten after ten minutes, however long it takes to fill them.
        assertFalse(bucket.isFull(later(1)), "forgetting it would be a free request");
        assertTrue(bucket.isFull(later(3)));
    }
}
