package com.ordertrail.domain;

import com.fasterxml.jackson.annotation.JsonValue;

public enum SlaStatus {
    DELIVERED_ON_TIME, DELIVERED_LATE, ON_TRACK, AT_RISK,
    BREACHED,      // promise passed and still not delivered
    STUCK,         // no tracking update for too long
    NOT_SHIPPED,   // order exists in PostgreSQL, no tracking at all yet
    RETURNED;

    @JsonValue
    public String value() {
        return name().toLowerCase();
    }

    public static SlaStatus fromValue(String v) {
        return valueOf(v.toUpperCase());
    }
}
