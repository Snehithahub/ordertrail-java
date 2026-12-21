package com.ordertrail.order;

import com.ordertrail.domain.OrderRow;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<CustomerOrder, String> {

    String ROW = "new com.ordertrail.domain.OrderRow(o.orderId, o.customerId, o.warehouse.warehouseId, "
            + "o.carrier.carrierId, o.amountPaise, o.createdAt, o.promisedBy)";

    /**
     * Keyset pagination on (created_at, order_id): each page is one range read on orders_created_idx, no OFFSET.
     * The first page passes after = (from, "").
     */
    @Query("select " + ROW + " from CustomerOrder o where o.cancelled = false"
            + " and o.createdAt >= :from and o.createdAt < :to"
            + " and (o.createdAt > :afterAt or (o.createdAt = :afterAt and o.orderId > :afterId))"
            + " order by o.createdAt, o.orderId")
    List<OrderRow> page(@Param("from") Instant from, @Param("to") Instant to,
                        @Param("afterAt") Instant afterAt, @Param("afterId") String afterId, Limit limit);

    @Query("select " + ROW + " from CustomerOrder o where o.cancelled = false"
            + " and o.warehouse.warehouseId = :warehouseId and o.createdAt >= :from and o.createdAt < :to"
            + " and (o.createdAt > :afterAt or (o.createdAt = :afterAt and o.orderId > :afterId))"
            + " order by o.createdAt, o.orderId")
    List<OrderRow> pageForWarehouse(@Param("warehouseId") String warehouseId, @Param("from") Instant from,
                                    @Param("to") Instant to, @Param("afterAt") Instant afterAt,
                                    @Param("afterId") String afterId, Limit limit);

    @Query("select " + ROW + " from CustomerOrder o where o.orderId = :orderId and o.cancelled = false")
    Optional<OrderRow> findRow(@Param("orderId") String orderId);
}
