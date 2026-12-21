package com.ordertrail.web;

import jakarta.validation.constraints.NotNull;

import java.time.Duration;
import java.time.OffsetDateTime;

public record ScanRequest(@NotNull OffsetDateTime createdFrom, @NotNull OffsetDateTime createdTo,
                          String warehouseId, Boolean writeAlerts) {
    public static final int MAX_WINDOW_DAYS = 31;

    public static void checkWindow(OffsetDateTime from, OffsetDateTime to) {
        if (!to.isAfter(from)) throw new IllegalArgumentException("created_to must be after created_from");
        if (Duration.between(from, to).compareTo(Duration.ofDays(MAX_WINDOW_DAYS)) > 0) {
            throw new IllegalArgumentException("window can be at most " + MAX_WINDOW_DAYS + " days");
        }
    }
}
