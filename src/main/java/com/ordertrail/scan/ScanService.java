package com.ordertrail.scan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordertrail.config.OrderTrailProperties;
import com.ordertrail.domain.OrderRow;
import com.ordertrail.domain.OrderSla;
import com.ordertrail.event.EventStore;
import com.ordertrail.order.OrderRepository;
import com.ordertrail.sla.SlaRules;
import com.ordertrail.sla.SlaSummary;
import com.ordertrail.sla.SlaSummary.GroupBy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * SLA scan: page orders out of PostgreSQL, fetch each page's events from DynamoDB in parallel, evaluate every
 * order, write alerts back to DynamoDB and return per-warehouse and per-carrier summaries.
 */
@Service
public class ScanService {
    private static final Logger log = LoggerFactory.getLogger(ScanService.class);
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final OrderRepository orders;
    private final EventStore events;
    private final SlaRules rules;
    private final OrderTrailProperties props;
    private final ObjectMapper json;

    public ScanService(OrderRepository orders, EventStore events, SlaRules rules, OrderTrailProperties props,
                       ObjectMapper json) {
        this.orders = orders;
        this.events = events;
        this.rules = rules;
        this.props = props;
        this.json = json;
    }

    /** Pages of orders in [from, to), oldest first, via keyset pagination. */
    public void forEachPage(Instant from, Instant to, String warehouseId, Consumer<List<OrderRow>> fn) {
        Instant afterAt = from;
        String afterId = "";
        Limit limit = Limit.of(props.scanPageSize());
        while (true) {
            List<OrderRow> page = warehouseId == null
                    ? orders.page(from, to, afterAt, afterId, limit)
                    : orders.pageForWarehouse(warehouseId, from, to, afterAt, afterId, limit);
            if (page.isEmpty()) return;
            fn.accept(page);
            if (page.size() < props.scanPageSize()) return;
            OrderRow last = page.getLast();
            afterAt = last.createdAt();
            afterId = last.orderId();
        }
    }

    public List<OrderSla> evaluateWindow(Instant from, Instant to, Instant now, String warehouseId, int[] pages) {
        List<OrderSla> results = new ArrayList<>();
        forEachPage(from, to, warehouseId, page -> {
            pages[0]++;
            Map<String, List<com.ordertrail.domain.TrackingEvent>> byOrder =
                    events.eventsForMany(page.stream().map(OrderRow::orderId).toList());
            for (OrderRow o : page) results.add(rules.evaluate(o, byOrder.get(o.orderId()), now));
        });
        return results;
    }

    public Map<String, Object> run(Instant from, Instant to, Instant now, String warehouseId, boolean writeAlerts) {
        long t0 = System.nanoTime();
        int[] pages = {0};
        List<OrderSla> results = evaluateWindow(from, to, now, warehouseId, pages);
        List<OrderSla> alerts = results.stream().filter(SlaRules::needsAlert).toList();
        int written = writeAlerts && !alerts.isEmpty() ? events.writeAlerts(now.atOffset(ZoneOffset.UTC).toLocalDate(), alerts) : 0;
        double took = Math.round((System.nanoTime() - t0) / 1e6) / 1000.0;
        log.info("scan done orders={} pages={} alerts={} seconds={}", results.size(), pages[0], alerts.size(), took);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("window", Map.of("from", from.toString(), "to", to.toString()));
        report.put("orders", results.size());
        report.put("pages", pages[0]);
        report.put("alerts", alerts.size());
        report.put("alerts_written", written);
        report.put("seconds", took);
        report.put("by_warehouse", SlaSummary.summarise(results, GroupBy.WAREHOUSE_ID));
        report.put("by_carrier", SlaSummary.summarise(results, GroupBy.CARRIER_ID));
        if (props.reportDir() != null && !props.reportDir().isBlank()) {
            Path file = Path.of(props.reportDir(), "scan-" + FILE_TS.format(now) + ".json");
            Map<String, Object> full = new LinkedHashMap<>(report);
            full.put("alert_orders", alerts.stream().map(OrderSla::orderId).toList());
            try {
                Files.createDirectories(file.getParent());
                json.writeValue(file.toFile(), full);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            report.put("report_file", file.toString());
        }
        return report;
    }
}
