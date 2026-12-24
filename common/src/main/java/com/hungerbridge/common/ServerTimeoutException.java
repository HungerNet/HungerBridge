package com.hungerbridge.common;

/** The server thread did not finish something in time, or takes no more work (HTTP 504). */
public final class ServerTimeoutException extends Exception {

    private final boolean started;

    /** @param started false: it was not run and never will be; true: it is still running */
    public ServerTimeoutException(long timeoutMs, boolean started) {
        super(started
                ? "Still running on the server after " + timeoutMs + " ms, so its result is unknown"
                : "The server did not get to it within " + timeoutMs + " ms, so it was not run");
        this.started = started;
    }

    private ServerTimeoutException(String message) {
        super(message);
        this.started = false;
    }

    static ServerTimeoutException stopping() {
        return new ServerTimeoutException("The server is stopping, so it was not run");
    }

    /** The {@code reason} of the error response. */
    public String reason() {
        return started ? "still_running" : "not_run";
    }
}
