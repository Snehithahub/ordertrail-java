package com.ordertrail.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.time.Instant;

/** One row of {@code orders}. Warehouse and carrier are lazy: the scan reads a projection and never loads them. */
@Entity
@Table(name = "orders")
public class CustomerOrder {
    @Id
    @Column(name = "order_id")
    private String orderId;

    @Column(name = "customer_id", nullable = false)
    private String customerId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "warehouse_id", nullable = false)
    private Warehouse warehouse;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "carrier_id", nullable = false)
    private Carrier carrier;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "promised_by", nullable = false)
    private Instant promisedBy;

    @Column(nullable = false)
    private boolean cancelled;

    protected CustomerOrder() {
    }

    public CustomerOrder(String orderId, String customerId, Warehouse warehouse, Carrier carrier, long amountPaise,
                         Instant createdAt, Instant promisedBy) {
        this.orderId = orderId;
        this.customerId = customerId;
        this.warehouse = warehouse;
        this.carrier = carrier;
        this.amountPaise = amountPaise;
        this.createdAt = createdAt;
        this.promisedBy = promisedBy;
    }

    public String getOrderId() {
        return orderId;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public void cancel() {
        this.cancelled = true;
    }
}
