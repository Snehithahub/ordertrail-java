package com.ordertrail.domain;

/** Carrier tracking event types. {@code stage} is the normal forward order; 0 means "not part of the forward flow". */
public enum EventType {
    PICKED(1), SHIPPED(2), IN_TRANSIT(3), OUT_FOR_DELIVERY(4), DELIVERED(5),
    EXCEPTION(0),   // carrier reported a problem (address not found, damaged ...)
    RETURNED(0);    // ends the trail

    public final int stage;

    EventType(int stage) {
        this.stage = stage;
    }
}
