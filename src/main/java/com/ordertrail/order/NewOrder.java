package com.ordertrail.order;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;

import java.time.OffsetDateTime;

/** Body of POST /orders. promised_by is not sent: it is derived from the carrier's SLA. */
public record NewOrder(
        @NotNull @Pattern(regexp = "^[A-Za-z0-9_\\-]{1,64}$") String orderId,
        @NotNull @Pattern(regexp = "^[A-Za-z0-9_\\-]{1,64}$") String customerId,
        @NotNull String warehouseId,
        @NotNull String carrierId,
        @NotNull @PositiveOrZero Long amountPaise,
        OffsetDateTime createdAt) {
}
