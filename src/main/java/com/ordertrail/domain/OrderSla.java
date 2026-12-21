package com.ordertrail.domain;

import java.time.Instant;
import java.util.List;

public record OrderSla(String orderId, String warehouseId, String carrierId, SlaStatus status, Instant promisedBy,
                       EventType lastEvent, Instant lastEventAt, Instant deliveredAt, Double hoursLate,
                       List<Issue> issues) {
}
