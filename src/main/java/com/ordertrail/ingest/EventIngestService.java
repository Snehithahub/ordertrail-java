package com.ordertrail.ingest;

import com.ordertrail.domain.TrackingEvent;
import com.ordertrail.event.DuplicateEventException;
import com.ordertrail.event.EventStore;
import com.ordertrail.order.OrderService;
import org.springframework.stereotype.Service;

/** One ingest path for both the HTTP webhook and the Kafka topic. */
@Service
public class EventIngestService {
    public enum Outcome { CREATED, DUPLICATE }

    public static class UnknownOrderException extends RuntimeException {
        public UnknownOrderException(String orderId) {
            super("unknown order " + orderId, null, false, false);
        }
    }

    private final OrderService orders;
    private final EventStore events;

    public EventIngestService(OrderService orders, EventStore events) {
        this.orders = orders;
        this.events = events;
    }

    /** Throws UnknownOrderException or ConflictingEventException; a retry of a stored event is DUPLICATE. */
    public Outcome ingest(TrackingEvent e) {
        // Cross-store integrity: an event must belong to an order that exists in PostgreSQL.
        if (!orders.exists(e.orderId())) throw new UnknownOrderException(e.orderId());
        try {
            events.putEvent(e);
            return Outcome.CREATED;
        } catch (DuplicateEventException dup) {
            return Outcome.DUPLICATE;
        }
    }
}
