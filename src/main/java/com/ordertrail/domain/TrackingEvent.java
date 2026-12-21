package com.ordertrail.domain;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;

/**
 * A tracking event as a carrier posts it (webhook or Kafka). Stored in DynamoDB.
 * {@code at} must carry a UTC offset: Jackson rejects a timestamp without one.
 */
public record TrackingEvent(
        @NotNull @Size(min = 1, max = 64) @Pattern(regexp = "^[A-Za-z0-9_\\-]+$") String eventId,
        @NotNull @Size(min = 1, max = 64) @Pattern(regexp = "^[A-Za-z0-9_\\-]+$") String orderId,
        @NotNull EventType type,
        @NotNull OffsetDateTime at,
        @Size(max = 120) String location,
        @Size(max = 500) String note) {

    public static TrackingEvent of(String eventId, String orderId, EventType type, OffsetDateTime at) {
        return new TrackingEvent(eventId, orderId, type, at, null, null);
    }
}
