package com.hungerbridge.common.stream;

import com.google.gson.JsonObject;

/** One numbered event of an {@link EventLog}, as clients get it. */
public interface StreamEvent {

    /** Position in this JVM's sequence: starts at 1, strictly increasing. */
    long seq();

    /** The SSE {@code event} field. */
    String type();

    JsonObject toJson();

    /** Characters this event keeps in memory. */
    long weight();
}
