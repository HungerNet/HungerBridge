package com.hungerbridge.common;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Work that an HTTP thread hands to the server thread and waits for. Once the waiting thread
 * gave up, a task that has not started never does: a command must not run minutes after its
 * caller was told that it failed. Platforms only decide which thread runs it.
 */
public final class ServerTask<T> implements Runnable {

    private final Callable<T> work;
    private final CompletableFuture<T> result = new CompletableFuture<>();
    /** Set by whoever comes first: the server thread that starts, or the waiting thread that gives up. */
    private final AtomicBoolean decided = new AtomicBoolean();

    public ServerTask(Callable<T> work) {
        this.work = work;
    }

    @Override
    public void run() {
        if (!decided.compareAndSet(false, true)) return;
        try {
            result.complete(work.call());
        } catch (Throwable t) {
            result.completeExceptionally(t);
        }
    }

    /** The task can't run: a player left. */
    public void fail(Throwable reason) {
        result.completeExceptionally(reason);
    }

    /** The server is stopping and takes no more work, so the task never runs. */
    public void refuse() {
        if (decided.compareAndSet(false, true)) result.completeExceptionally(ServerTimeoutException.stopping());
    }

    /**
     * @throws ServerTimeoutException not finished in time, or {@link #refuse refused}
     * @throws ExecutionException     the work failed
     */
    public T await(long timeoutMs) throws ServerTimeoutException, ExecutionException {
        try {
            return result.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw giveUp(timeoutMs);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ServerTimeoutException refused) throw refused;
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw giveUp(timeoutMs);
        }
    }

    /** {@link #await}, or {@code fallback} when that fails: for reading a metric. */
    public T awaitOr(T fallback, long timeoutMs) {
        try {
            T value = await(timeoutMs);
            return value != null ? value : fallback;
        } catch (ServerTimeoutException | ExecutionException e) {
            return fallback;
        }
    }

    private ServerTimeoutException giveUp(long timeoutMs) {
        return new ServerTimeoutException(timeoutMs, !decided.compareAndSet(false, true));
    }
}
