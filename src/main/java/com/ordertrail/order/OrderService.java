package com.ordertrail.order;

import com.ordertrail.domain.OrderRow;
import com.ordertrail.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

@Service
public class OrderService {
    private final OrderRepository orders;
    private final WarehouseRepository warehouses;
    private final CarrierRepository carriers;
    private final Clock clock;

    public OrderService(OrderRepository orders, WarehouseRepository warehouses, CarrierRepository carriers, Clock clock) {
        this.orders = orders;
        this.warehouses = warehouses;
        this.carriers = carriers;
        this.clock = clock;
    }

    /** Validates both references and derives promised_by from the carrier's SLA, in one transaction. */
    @Transactional
    public OrderRow create(NewOrder req) {
        if (orders.existsById(req.orderId())) {
            throw new ApiException(HttpStatus.CONFLICT, "order " + req.orderId() + " already exists");
        }
        Warehouse wh = warehouses.findById(req.warehouseId())
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown warehouse " + req.warehouseId()));
        Carrier carrier = carriers.findById(req.carrierId())
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown carrier " + req.carrierId()));
        Instant created = (req.createdAt() != null ? req.createdAt().toInstant() : clock.instant()).truncatedTo(ChronoUnit.MICROS);
        Instant promised = created.plus(Duration.ofHours(carrier.getSlaHours()));
        orders.save(new CustomerOrder(req.orderId(), req.customerId(), wh, carrier, req.amountPaise(), created, promised));
        return new OrderRow(req.orderId(), req.customerId(), wh.getWarehouseId(), carrier.getCarrierId(),
                req.amountPaise(), created, promised);
    }

    @Transactional(readOnly = true)
    public Optional<OrderRow> find(String orderId) {
        return orders.findRow(orderId);
    }

    @Transactional(readOnly = true)
    public boolean exists(String orderId) {
        return orders.existsById(orderId);
    }

    @Transactional
    public void cancel(String orderId) {
        CustomerOrder o = orders.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "order not found"));
        o.cancel(); // dirty checking writes the UPDATE at commit
    }
}
