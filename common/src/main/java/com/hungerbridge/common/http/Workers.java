package com.hungerbridge.common.http;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The threads that answer requests, one request each. SSE streams hold a thread for their
 * lifetime, so the pool must grow on demand (direct hand-off) instead of queueing behind a few
 * core threads. When all are busy, new requests are refused ({@code AbortPolicy}: the JDK closes
 * the connection). Running them on the calling thread would block the only thread that accepts
 * connections.
 *
 * <p>The JDK waits without limit for a client to take its answer. One that sends requests and
 * never reads would hold its thread for good, also with an address that the IP filter refuses, so
 * {@link #endStuckRequests} closes such connections.
 */
public final class Workers extends ThreadPoolExecutor {

    public static final int MAX_WORKERS = 512;

    /**
     * For one request: at most 10 seconds until it has arrived and a few more on the server
     * thread, so nearly all of it is for a slow client to take the answer.
     */
    static final long MAX_REQUEST_SECONDS = 60L;

    private static final class Worker extends Thread {
        /** When the time of its request began ({@code System.nanoTime}); {@code null} while nothing is limited. */
        private Long started;

        private Worker(Runnable work, String name) {
            super(work, name);
            setDaemon(true);
        }

        private synchronized void limitTime(boolean limited) {
            started = limited ? System.nanoTime() : null;
        }

        /** Whoever is interrupted while reading or writing a connection has it closed ({@link java.nio.channels.InterruptibleChannel}). */
        private synchronized void endIfStuck(long now) {
            if (started == null || now - started <= TimeUnit.SECONDS.toNanos(MAX_REQUEST_SECONDS)) return;
            started = null;
            interrupt();
        }
    }

    private final Set<Worker> busy = ConcurrentHashMap.newKeySet();

    public Workers() {
        super(4, MAX_WORKERS, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), new AbortPolicy());
        AtomicInteger ids = new AtomicInteger();
        setThreadFactory(work -> new Worker(work, "HungerBridge-Http-" + ids.incrementAndGet()));
    }

    @Override
    protected void beforeExecute(Thread thread, Runnable request) {
        Worker worker = (Worker) thread;
        worker.limitTime(true);
        busy.add(worker);
    }

    @Override
    protected void afterExecute(Runnable request, Throwable failure) {
        Worker worker = (Worker) Thread.currentThread();
        busy.remove(worker);
        worker.limitTime(false); // from here on no interrupt can hit the next request
    }

    /**
     * For a stream: the time limit does not apply to the calling thread's request while it is one,
     * and starts anew when it ends.
     */
    public static void limitTime(boolean limited) {
        if (Thread.currentThread() instanceof Worker worker) worker.limitTime(limited);
    }

    /** Ends the requests that take longer than {@link #MAX_REQUEST_SECONDS}. To be called every few seconds. */
    public void endStuckRequests() {
        endStuckRequests(System.nanoTime());
    }

    /** @param now of {@code System.nanoTime} */
    void endStuckRequests(long now) {
        busy.forEach(worker -> worker.endIfStuck(now));
    }
}
