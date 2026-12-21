package com.ordertrail.event;

/** Same event_id already stored with the same content: a safe retry. */
public class DuplicateEventException extends RuntimeException {
    public DuplicateEventException(String eventId) {
        super(eventId, null, false, false);
    }
}
