package com.ordertrail.domain;

import com.fasterxml.jackson.annotation.JsonValue;

/** Data-quality problems found while joining an order with its events. */
public enum Issue {
    OUT_OF_ORDER,          // e.g. DELIVERED arrives before SHIPPED
    EVENT_BEFORE_ORDER,    // event stamped before the order existed (clock skew or wrong order id)
    CARRIER_EXCEPTION;

    @JsonValue
    public String value() {
        return name().toLowerCase();
    }
}
