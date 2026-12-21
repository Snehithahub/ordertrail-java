package com.ordertrail.domain;

import java.time.Instant;

/** Read model of one order, as the scan needs it (a JPQL constructor projection, no entity loading). */
public record OrderRow(String orderId, String customerId, String warehouseId, String carrierId,
                       long amountPaise, Instant createdAt, Instant promisedBy) {
}
