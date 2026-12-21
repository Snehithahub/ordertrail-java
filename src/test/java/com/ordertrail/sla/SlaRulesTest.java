package com.ordertrail.sla;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordertrail.domain.EventType;
import com.ordertrail.domain.Issue;
import com.ordertrail.domain.OrderRow;
import com.ordertrail.domain.OrderSla;
import com.ordertrail.domain.SlaStatus;
import com.ordertrail.domain.TrackingEvent;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static com.ordertrail.domain.EventType.DELIVERED;
import static com.ordertrail.domain.EventType.EXCEPTION;
import static com.ordertrail.domain.EventType.IN_TRANSIT;
import static com.ordertrail.domain.EventType.OUT_FOR_DELIVERY;
import static com.ordertrail.domain.EventType.PICKED;
import static com.ordertrail.domain.EventType.RETURNED;
import static com.ordertrail.domain.EventType.SHIPPED;
import static org.assertj.core.api.Assertions.assertThat;

class SlaRulesTest {
    static final Instant NOW = Instant.parse("2026-12-20T06:00:00Z");
    final SlaRules rules = new SlaRules(48, 0.8);

    static OrderRow order(double ageH, double slaH) {
        return order("O1", "WH-HYD", "C-FAST", ageH, slaH);
    }

    static OrderRow order(String id, String wh, String carrier, double ageH, double slaH) {
        Instant created = NOW.minus(h(ageH));
        return new OrderRow(id, "C1", wh, carrier, 100, created, created.plus(h(slaH)));
    }

    static Duration h(double hours) {
        return Duration.ofSeconds(Math.round(hours * 3600));
    }

    static TrackingEvent ev(OrderRow o, EventType t, double atH) {
        return ev(o, t, atH, t.name());
    }

    static TrackingEvent ev(OrderRow o, EventType t, double atH, String suffix) {
        return TrackingEvent.of(o.orderId() + "-" + suffix, o.orderId(), t,
                o.createdAt().plus(h(atH)).atOffset(ZoneOffset.UTC));
    }

    @Test
    void deliveredOnTime() {
        OrderRow o = order(100, 48);
        OrderSla r = rules.evaluate(o, List.of(ev(o, SHIPPED, 2), ev(o, DELIVERED, 40)), NOW);
        assertThat(r.status()).isEqualTo(SlaStatus.DELIVERED_ON_TIME);
        assertThat(r.hoursLate()).isZero();
        assertThat(SlaRules.needsAlert(r)).isFalse();
    }

    @Test
    void deliveredLateReportsHours() {
        OrderRow o = order(100, 48);
        OrderSla r = rules.evaluate(o, List.of(ev(o, SHIPPED, 2), ev(o, DELIVERED, 58.5)), NOW);
        assertThat(r.status()).isEqualTo(SlaStatus.DELIVERED_LATE);
        assertThat(r.hoursLate()).isEqualTo(10.5);
    }

    @Test
    void deliveredExactlyOnPromiseIsOnTime() {
        OrderRow o = order(100, 48);
        assertThat(rules.evaluate(o, List.of(ev(o, DELIVERED, 48)), NOW).status()).isEqualTo(SlaStatus.DELIVERED_ON_TIME);
    }

    @Test
    void noEventsBeforePromiseIsNotShipped() {
        assertThat(rules.evaluate(order(5, 48), List.of(), NOW).status()).isEqualTo(SlaStatus.NOT_SHIPPED);
    }

    @Test
    void noEventsAfterPromiseIsBreached() {
        OrderSla r = rules.evaluate(order(60, 48), List.of(), NOW);
        assertThat(r.status()).isEqualTo(SlaStatus.BREACHED);
        assertThat(SlaRules.needsAlert(r)).isTrue();
    }

    @Test
    void openAfterPromiseIsBreachedWithHours() {
        OrderRow o = order(60, 48);
        OrderSla r = rules.evaluate(o, List.of(ev(o, SHIPPED, 2), ev(o, IN_TRANSIT, 55)), NOW);
        assertThat(r.status()).isEqualTo(SlaStatus.BREACHED);
        assertThat(r.hoursLate()).isEqualTo(12.0);
    }

    @Test
    void silentShipmentIsStuck() {
        OrderRow o = order(70, 96);
        assertThat(rules.evaluate(o, List.of(ev(o, SHIPPED, 5)), NOW).status()).isEqualTo(SlaStatus.STUCK);
    }

    @Test
    void stuckThresholdIsConfigurable() {
        OrderRow o = order(70, 96);
        assertThat(new SlaRules(100, 0.8).evaluate(o, List.of(ev(o, SHIPPED, 5)), NOW).status())
                .isEqualTo(SlaStatus.ON_TRACK);
    }

    @Test
    void atRiskWhenMostTimeUsedAndNotOutForDelivery() {
        OrderRow o = order(43, 48);
        assertThat(rules.evaluate(o, List.of(ev(o, IN_TRANSIT, 40)), NOW).status()).isEqualTo(SlaStatus.AT_RISK);
    }

    @Test
    void outForDeliveryLateInWindowIsOnTrack() {
        OrderRow o = order(43, 48);
        assertThat(rules.evaluate(o, List.of(ev(o, IN_TRANSIT, 30), ev(o, OUT_FOR_DELIVERY, 42)), NOW).status())
                .isEqualTo(SlaStatus.ON_TRACK);
    }

    @Test
    void returnedWithException() {
        OrderRow o = order(100, 48);
        OrderSla r = rules.evaluate(o, List.of(ev(o, SHIPPED, 3), ev(o, EXCEPTION, 20), ev(o, RETURNED, 30)), NOW);
        assertThat(r.status()).isEqualTo(SlaStatus.RETURNED);
        assertThat(r.issues()).containsExactly(Issue.CARRIER_EXCEPTION);
        assertThat(SlaRules.needsAlert(r)).isTrue();
    }

    @Test
    void outOfOrderEventsFlaggedButStatusKept() {
        OrderRow o = order(100, 48);
        OrderSla r = rules.evaluate(o, List.of(ev(o, PICKED, 1), ev(o, DELIVERED, 40), ev(o, SHIPPED, 45)), NOW);
        assertThat(r.status()).isEqualTo(SlaStatus.DELIVERED_ON_TIME);
        assertThat(r.issues()).contains(Issue.OUT_OF_ORDER);
    }

    @Test
    void eventBeforeOrderFlagged() {
        OrderRow o = order(100, 48);
        assertThat(rules.evaluate(o, List.of(ev(o, PICKED, -2), ev(o, DELIVERED, 40)), NOW).issues())
                .contains(Issue.EVENT_BEFORE_ORDER);
    }

    @Test
    void inputOrderOfEventsDoesNotMatter() {
        OrderRow o = order(100, 48);
        List<TrackingEvent> evs = List.of(ev(o, PICKED, 1), ev(o, SHIPPED, 3), ev(o, DELIVERED, 40));
        assertThat(rules.evaluate(o, evs, NOW)).isEqualTo(rules.evaluate(o, evs.reversed(), NOW));
    }

    @Test
    void repeatedInTransitIsNotOutOfOrder() {
        OrderRow o = order(30, 48);
        List<TrackingEvent> evs = List.of(ev(o, SHIPPED, 1), ev(o, IN_TRANSIT, 5, "1"), ev(o, IN_TRANSIT, 20, "2"));
        assertThat(rules.evaluate(o, evs, NOW).issues()).isEmpty();
    }

    @Test
    void summariseRatesAndPercentiles() {
        List<OrderSla> rs = new ArrayList<>();
        double[] late = {0, 0, 0, 5, 15};
        for (int i = 0; i < late.length; i++) {
            OrderRow o = order("O" + i, "WH-HYD", "C-FAST", 100, 48);
            rs.add(rules.evaluate(o, List.of(ev(o, DELIVERED, 48 + late[i])), NOW));
        }
        Map<String, Object> row = SlaSummary.summarise(rs, SlaSummary.GroupBy.WAREHOUSE_ID).getFirst();
        assertThat(row).containsEntry("orders", 5).containsEntry("on_time_rate", 0.6)
                .containsEntry("late_hours_p50", 10.0).containsEntry("late_hours_p90", 14.0);
    }

    @Test
    void summariseByCarrierWithNoDeliveries() {
        OrderSla r = rules.evaluate(order("A", "WH-HYD", "C-STD", 5, 48), List.of(), NOW);
        Map<String, Object> row = SlaSummary.summarise(List.of(r), SlaSummary.GroupBy.CARRIER_ID).getFirst();
        assertThat(row).containsEntry("carrier_id", "C-STD").containsEntry("on_time_rate", null)
                .containsEntry("late_hours_p50", null);
    }

    /** 3,000 orders from the Python generator (3 seeds): the Java rules must give the same status and issues. */
    @Test
    void matchesPythonAnswerKeyOnSyntheticData() throws Exception {
        JsonNode root;
        try (InputStream in = new GZIPInputStream(getClass().getResourceAsStream("/sla_parity_cases.json.gz"))) {
            root = new ObjectMapper().readTree(in);
        }
        Instant now = OffsetDateTime.parse(root.get("now").asText()).toInstant();
        int checked = 0;
        for (JsonNode c : root.get("cases")) {
            OrderRow o = new OrderRow(c.get("id").asText(), "C", c.get("wh").asText(), c.get("c").asText(), 1,
                    OffsetDateTime.parse(c.get("created").asText()).toInstant(),
                    OffsetDateTime.parse(c.get("promised").asText()).toInstant());
            List<TrackingEvent> evs = new ArrayList<>();
            for (JsonNode e : c.get("events")) {
                evs.add(TrackingEvent.of(e.get(0).asText(), o.orderId(), EventType.valueOf(e.get(1).asText()),
                        OffsetDateTime.parse(e.get(2).asText())));
            }
            OrderSla r = rules.evaluate(o, evs, now);
            List<String> issues = new ArrayList<>();
            c.get("issues").forEach(i -> issues.add(i.asText()));
            assertThat(r.status().value()).as(o.orderId()).isEqualTo(c.get("status").asText());
            assertThat(r.issues().stream().map(Issue::value).toList()).as(o.orderId()).isEqualTo(issues);
            checked++;
        }
        assertThat(checked).isEqualTo(3000);
    }
}
