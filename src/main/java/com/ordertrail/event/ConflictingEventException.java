package com.ordertrail.event;

/** Same event_id already stored with different content. */
public class ConflictingEventException extends RuntimeException {
    public ConflictingEventException(String eventId) {
        super(eventId, null, false, false);
    }
}
