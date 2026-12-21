package com.ordertrail.web;

import com.ordertrail.domain.OrderRow;
import com.ordertrail.domain.TrackingEvent;
import com.ordertrail.event.EventStore;
import com.ordertrail.ingest.EventIngestService;
import com.ordertrail.order.NewOrder;
import com.ordertrail.order.OrderService;
import com.ordertrail.scan.ScanService;
import com.ordertrail.sla.SlaRules;
import com.ordertrail.sla.SlaSummary;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * /health is what the load balancer checks: process only. It deliberately does not touch PostgreSQL or DynamoDB,
 * or a short database blip would mark every instance unhealthy and the Auto Scaling group would replace healthy
 * machines. /ready checks both stores, for people and deploy scripts.
 */
@RestController
public class OrderTrailController {
    private final OrderService orders;
    private final EventStore events;
    private final EventIngestService ingest;
    private final ScanService scans;
    private final SlaRules rules;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public OrderTrailController(OrderService orders, EventStore events, EventIngestService ingest, ScanService scans,
                                SlaRules rules, JdbcTemplate jdbc, Clock clock) {
        this.orders = orders;
        this.events = events;
        this.ingest = ingest;
        this.scans = scans;
        this.rules = rules;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @GetMapping("/ready")
    ResponseEntity<Map<String, Object>> ready() {
        Map<String, String> checks = new LinkedHashMap<>();
        checks.put("postgres", check(() -> Integer.valueOf(1).equals(jdbc.queryForObject("SELECT 1", Integer.class))));
        checks.put("dynamodb", check(events::ping));
        boolean ok = checks.values().stream().allMatch("ok"::equals);
        return ResponseEntity.status(ok ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", ok ? "ok" : "degraded", "checks", checks));
    }

    private static String check(java.util.function.BooleanSupplier fn) {
        try {
            return fn.getAsBoolean() ? "ok" : "down";
        } catch (RuntimeException e) {
            return "down: " + e.getClass().getSimpleName();
        }
    }

    @PostMapping("/orders")
    ResponseEntity<OrderRow> createOrder(@Valid @RequestBody NewOrder req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(orders.create(req));
    }

    @PostMapping("/orders/{orderId}/cancel")
    Map<String, String> cancel(@PathVariable String orderId) {
        orders.cancel(orderId);
        return Map.of("status", "cancelled", "order_id", orderId);
    }

    @PostMapping("/events")
    ResponseEntity<Map<String, String>> postEvent(@Valid @RequestBody TrackingEvent e) {
        try {
            EventIngestService.Outcome out = ingest.ingest(e);
            HttpStatus code = out == EventIngestService.Outcome.CREATED ? HttpStatus.CREATED : HttpStatus.OK;
            return ResponseEntity.status(code).body(Map.of("status", out.name().toLowerCase(), "event_id", e.eventId()));
        } catch (EventIngestService.UnknownOrderException u) {
            throw new ApiException(HttpStatus.NOT_FOUND, u.getMessage());
        }
    }

    @GetMapping("/orders/{orderId}")
    Map<String, Object> getOrder(@PathVariable String orderId) {
        OrderRow order = orders.find(orderId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "order not found"));
        List<TrackingEvent> evs = events.eventsFor(orderId).stream()
                .sorted(Comparator.comparing(TrackingEvent::at)).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order", order);
        out.put("events", evs);
        out.put("sla", rules.evaluate(order, evs, clock.instant()));
        return out;
    }

    @PostMapping("/scans")
    Map<String, Object> scan(@Valid @RequestBody ScanRequest req) {
        ScanRequest.checkWindow(req.createdFrom(), req.createdTo());
        return scans.run(req.createdFrom().toInstant(), req.createdTo().toInstant(), clock.instant(),
                req.warehouseId(), req.writeAlerts() == null || req.writeAlerts());
    }

    @GetMapping("/alerts")
    Map<String, Object> alerts(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day) {
        LocalDate d = day != null ? day : LocalDate.now(clock.withZone(ZoneOffset.UTC));
        List<Map<String, Object>> items = events.alertsFor(d);
        return Map.of("day", d.toString(), "count", items.size(), "alerts", items);
    }

    @GetMapping("/reports/sla")
    Map<String, Object> report(@RequestParam("created_from") OffsetDateTime from,
                               @RequestParam("created_to") OffsetDateTime to,
                               @RequestParam(name = "group_by", defaultValue = "warehouse_id") String groupBy) {
        ScanRequest.checkWindow(from, to);
        SlaSummary.GroupBy by = SlaSummary.GroupBy.fromField(groupBy);
        Instant now = clock.instant();
        var results = scans.evaluateWindow(from.toInstant(), to.toInstant(), now, null, new int[1]);
        return Map.of("group_by", by.field, "rows", SlaSummary.summarise(results, by));
    }
}
