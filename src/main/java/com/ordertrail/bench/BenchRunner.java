package com.ordertrail.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordertrail.domain.OrderSla;
import com.ordertrail.domain.SlaStatus;
import com.ordertrail.event.EventStore;
import com.ordertrail.scan.ScanService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * End-to-end check against the answer key that the Python seed script writes (same data, same table layout):
 * scan every order 3 times, compare each order's status and issues with the key, count stored alerts.
 * Run: java -jar target/ordertrail.jar --spring.main.web-application-type=none --ordertrail.bench.key=bench/expected.json
 */
@Component
@ConditionalOnProperty("ordertrail.bench.key")
public class BenchRunner implements ApplicationRunner {
    private final ScanService scans;
    private final EventStore events;
    private final ObjectMapper json;
    private final ConfigurableApplicationContext ctx;

    public BenchRunner(ScanService scans, EventStore events, ObjectMapper json, ConfigurableApplicationContext ctx) {
        this.scans = scans;
        this.events = events;
        this.json = json;
        this.ctx = ctx;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        String keyPath = ctx.getEnvironment().getRequiredProperty("ordertrail.bench.key");
        String outPath = ctx.getEnvironment().getProperty("ordertrail.bench.out", "results/bench.json");
        JsonNode key = json.readTree(new File(keyPath));
        Instant now = OffsetDateTime.parse(key.get("now").asText()).toInstant();
        Instant from = now.minus(Duration.ofDays(60)), to = now.plusSeconds(1);

        List<Double> runs = new ArrayList<>();
        Map<String, Object> last = null;
        for (int i = 0; i < 3; i++) {
            last = scans.run(from, to, now, null, true);
            runs.add((Double) last.get("seconds"));
        }

        int wrong = 0;
        Map<String, Integer> confusion = new TreeMap<>();
        Set<String> expectedAlerts = new HashSet<>();
        JsonNode expected = key.get("expected");
        for (OrderSla r : scans.evaluateWindow(from, to, now, null, new int[1])) {
            JsonNode exp = expected.get(r.orderId());
            String expStatus = exp.get(0).asText();
            List<String> expIssues = new ArrayList<>();
            exp.get(1).forEach(n -> expIssues.add(n.asText()));
            List<String> gotIssues = r.issues().stream().map(i -> i.value()).toList();
            if (!r.status().value().equals(expStatus) || !gotIssues.equals(expIssues)) {
                wrong++;
                confusion.merge(expStatus + "->" + r.status().value(), 1, Integer::sum);
            }
            SlaStatus s = SlaStatus.fromValue(expStatus);
            if (s == SlaStatus.BREACHED || s == SlaStatus.STUCK || s == SlaStatus.AT_RISK || !expIssues.isEmpty()) {
                expectedAlerts.add(r.orderId());
            }
        }
        Set<String> stored = new HashSet<>();
        events.alertsFor(now.atOffset(ZoneOffset.UTC).toLocalDate()).forEach(a -> stored.add((String) a.get("order_id")));
        Set<String> missed = new HashSet<>(expectedAlerts);
        missed.removeAll(stored);
        Set<String> falseAlerts = new HashSet<>(stored);
        falseAlerts.removeAll(expectedAlerts);

        List<Double> sorted = runs.stream().sorted().toList();
        double median = sorted.get(1);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("orders", last.get("orders"));
        result.put("events", key.get("events").asInt());
        result.put("pages", last.get("pages"));
        result.put("scan_seconds_runs", runs);
        result.put("scan_seconds_median", median);
        result.put("orders_per_second", Math.round((Integer) last.get("orders") / median));
        result.put("status_mismatches", wrong);
        result.put("confusion", confusion);
        result.put("expected_alerts", expectedAlerts.size());
        result.put("alerts_stored", stored.size());
        result.put("missed_alerts", missed.size());
        result.put("false_alerts", falseAlerts.size());
        result.put("java", Runtime.version().toString());
        result.put("note", "local docker: postgres:16-alpine + amazon/dynamodb-local; BatchGetItem of per-order SUMMARY "
                + "items, 100 keys per call, calls on virtual threads capped by ordertrail.ddb-parallelism");
        File out = new File(outPath);
        if (out.getParentFile() != null) out.getParentFile().mkdirs();
        json.writerWithDefaultPrettyPrinter().writeValue(out, result);
        System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        int code = wrong == 0 && missed.isEmpty() && falseAlerts.isEmpty() ? 0 : 1;
        System.exit(SpringApplication.exit(ctx, () -> code));
    }
}
