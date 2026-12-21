package com.ordertrail.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "carriers")
public class Carrier {
    @Id
    @Column(name = "carrier_id")
    private String carrierId;

    @Column(nullable = false)
    private String name;

    /** Promised door-to-door time; an order's promised_by is created_at plus this. */
    @Column(name = "sla_hours", nullable = false)
    private int slaHours;

    protected Carrier() {
    }

    public Carrier(String carrierId, String name, int slaHours) {
        this.carrierId = carrierId;
        this.name = name;
        this.slaHours = slaHours;
    }

    public String getCarrierId() {
        return carrierId;
    }

    public String getName() {
        return name;
    }

    public int getSlaHours() {
        return slaHours;
    }
}
