package com.hungerbridge.common.stream;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-client queue between an {@link EventLog} (any thread) and the client's writer
 * thread. Offering never blocks; a full queue disconnects the client ({@link #overflowed()}),
 * which then resumes from its last event id instead of silently missing events.
 *
 * <p>A writer can block on a peer that stopped reading. The writer thread therefore brackets
 * its life with {@link #attachWriter}/{@link #detachWriter} and each write with
 * {@link #beginWrite}/{@link #endWrite}: closing the connection interrupts a write in
 * progress (the JDK then closes the socket, see {@link java.nio.channels.InterruptibleChannel}),
 * and a write that takes longer than {@value #MAX_WRITE_SECONDS} s closes the connection. The
 * connection counts as a client until its writer is gone.
 */
public final class StreamConnection implements AutoCloseable {

    public static final int QUEUE_SIZE = 1024;
    /** Characters of all queued events together. */
    static final long MAX_QUEUED_CHARS = 8L * 1024 * 1024;
    static final long MAX_WRITE_SECONDS = 30;

    /** Queue item asking the writer to send an SSE comment. */
    static final Object KEEPALIVE = new Object();
    private static final Object CLOSED = new Object();

    private final EventLog<?> distributor;
    private final String owner;
    private final String group;
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_SIZE + 1);
    private final AtomicLong queuedChars = new AtomicLong();
    private final AtomicBoolean active = new AtomicBoolean(true);
    private volatile boolean overflowed;
    /** The writer is to stop once the queue is empty, see {@link #finish}. */
    private volatile boolean finishing;
    private final CountDownLatch finished = new CountDownLatch(1);

    private final Object writerLock = new Object();
    /** Guarded by {@link #writerLock}, which is never held while taking the distributor's lock. */
    private Thread writer;
    private volatile boolean writerAttached;
    private boolean writing;
    private long writeStarted;

    StreamConnection(EventLog<?> distributor, String owner, String group) {
        this.distributor = distributor;
        this.owner = owner;
        this.group = group;
    }

    String owner() {
        return owner;
    }

    String group() {
        return group;
    }

    void offer(Object item) {
        if (!active.get() || finishing) return;
        long chars = item instanceof StreamEvent e ? e.weight() : 0L;
        if (queue.size() >= QUEUE_SIZE || queuedChars.addAndGet(chars) > MAX_QUEUED_CHARS || !queue.offer(item)) {
            overflowed = true;
            close();
        }
    }

    /**
     * Next item for the writer: a {@link StreamEvent}, {@link #isKeepalive keepalive}, or
     * {@code null} on timeout or when the connection is closed (check {@link #isActive()}).
     */
    public Object next(long timeout, TimeUnit unit) throws InterruptedException {
        Object item = queue.poll(timeout, unit);
        if (item instanceof StreamEvent e) queuedChars.addAndGet(-e.weight());
        if (item == CLOSED || item == null && finishing) {
            close();
            return null;
        }
        return item;
    }

    public static boolean isKeepalive(Object item) {
        return item == KEEPALIVE;
    }

    public boolean isActive() {
        return active.get();
    }

    /** True if the client was disconnected because it fell too far behind. */
    public boolean overflowed() {
        return overflowed;
    }

    /** The calling thread writes this connection until {@link #detachWriter}. */
    public void attachWriter() {
        synchronized (writerLock) {
            writer = Thread.currentThread();
        }
        writerAttached = true;
    }

    /** False when the connection was closed; nothing may be written then. */
    public boolean beginWrite() {
        synchronized (writerLock) {
            if (!active.get()) return false;
            writing = true;
            writeStarted = System.nanoTime();
            return true;
        }
    }

    public void endWrite() {
        synchronized (writerLock) {
            writing = false;
        }
    }

    public void detachWriter() {
        synchronized (writerLock) {
            writing = false;
            writer = null;
        }
        Thread.interrupted(); // close() may have interrupted a write that was just finishing
        writerAttached = false;
        finished.countDown();
        distributor.writerFinished(this);
    }

    boolean isWriterAttached() {
        return writerAttached;
    }

    void closeIfStuck() {
        boolean stuck;
        synchronized (writerLock) {
            stuck = writing && System.nanoTime() - writeStarted > TimeUnit.SECONDS.toNanos(MAX_WRITE_SECONDS);
        }
        if (stuck) close();
    }

    /** Takes no more events, and ends the connection when the writer has sent those in the queue. */
    void finish() {
        finishing = true;
        queue.offer(CLOSED); // wakes an idle writer; a full queue has an active one
    }

    void awaitFinished(long nanos) throws InterruptedException {
        if (writerAttached) finished.await(nanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void close() {
        if (!active.compareAndSet(true, false)) return;
        distributor.unregister(this);
        synchronized (writerLock) {
            if (writing && writer != Thread.currentThread()) writer.interrupt();
        }
        queue.clear();
        queue.offer(CLOSED); // wake the writer
    }
}
