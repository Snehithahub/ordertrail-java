package com.ordertrail.sla;

import com.ordertrail.domain.EventType;
import com.ordertrail.domain.Issue;
import com.ordertrail.domain.OrderRow;
import com.ordertrail.domain.OrderSla;
import com.ordertrail.domain.SlaStatus;
import com.ordertrail.domain.TrackingEvent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The core operation: join one PostgreSQL order with its DynamoDB tracking events and decide its SLA status.
 * Pure and stateless, so it is cheap to test and the scan can run it on thousands of orders per page.
 */
public final class SlaRules {

    public static final Set<SlaStatus> ALERT_STATUSES = EnumSet.of(SlaStatus.BREACHED, SlaStatus.STUCK, SlaStatus.AT_RISK);
    private static final Comparator<TrackingEvent> BY_TIME =
            Comparator.comparing((TrackingEvent e) -> e.at().toInstant()).thenComparing(TrackingEvent::eventId);

    private final double stuckAfterHours;
    private final double atRiskRatio;

    public SlaRules(double stuckAfterHours, double atRiskRatio) {
        this.stuckAfterHours = stuckAfterHours;
        this.atRiskRatio = atRiskRatio;
    }

    public OrderSla evaluate(OrderRow order, List<TrackingEvent> input, Instant now) {
        List<TrackingEvent> events = input.stream().sorted(BY_TIME).toList();
        List<Issue> issues = new ArrayList<>(3);

        // Data-quality checks across the two stores.
        if (events.stream().anyMatch(e -> e.at().toInstant().isBefore(order.createdAt()))) {
            issues.add(Issue.EVENT_BEFORE_ORDER);
        }
        int best = 0;
        for (TrackingEvent e : events) {
            int stage = e.type().stage;
            if (stage == 0) continue;
            if (stage < best) {
                issues.add(Issue.OUT_OF_ORDER);
                break;
            }
            best = stage;
        }
        if (events.stream().anyMatch(e -> e.type() == EventType.EXCEPTION)) {
            issues.add(Issue.CARRIER_EXCEPTION);
        }
        List<Issue> found = List.copyOf(issues);

        if (events.isEmpty()) {
            SlaStatus s = now.isAfter(order.promisedBy()) ? SlaStatus.BREACHED : SlaStatus.NOT_SHIPPED;
            return result(order, s, null, null, null, found);
        }
        TrackingEvent last = events.getLast();

        TrackingEvent delivered = events.stream().filter(e -> e.type() == EventType.DELIVERED).findFirst().orElse(null);
        if (delivered != null) {
            double late = hours(delivered.at().toInstant(), order.promisedBy());
            SlaStatus s = late > 0 ? SlaStatus.DELIVERED_LATE : SlaStatus.DELIVERED_ON_TIME;
            return result(order, s, last, delivered.at().toInstant(), round2(Math.max(late, 0.0)), found);
        }
        if (events.stream().anyMatch(e -> e.type() == EventType.RETURNED)) {
            return result(order, SlaStatus.RETURNED, last, null, null, found);
        }

        // Open shipment.
        if (now.isAfter(order.promisedBy())) {
            return result(order, SlaStatus.BREACHED, last, null, round2(hours(now, order.promisedBy())), found);
        }
        if (hours(now, last.at().toInstant()) >= stuckAfterHours) {
            return result(order, SlaStatus.STUCK, last, null, null, found);
        }
        double used = hours(now, order.createdAt()) / Math.max(hours(order.promisedBy(), order.createdAt()), 1e-9);
        boolean outForDelivery = events.stream().anyMatch(e -> e.type() == EventType.OUT_FOR_DELIVERY);
        if (used >= atRiskRatio && !outForDelivery) {
            return result(order, SlaStatus.AT_RISK, last, null, null, found);
        }
        return result(order, SlaStatus.ON_TRACK, last, null, null, found);
    }

    public static boolean needsAlert(OrderSla r) {
        return ALERT_STATUSES.contains(r.status()) || !r.issues().isEmpty();
    }

    private static OrderSla result(OrderRow o, SlaStatus s, TrackingEvent last, Instant deliveredAt, Double hoursLate,
                                   List<Issue> issues) {
        return new OrderSla(o.orderId(), o.warehouseId(), o.carrierId(), s, o.promisedBy(),
                last == null ? null : last.type(), last == null ? null : last.at().toInstant(),
                deliveredAt, hoursLate, issues);
    }

    static double hours(Instant a, Instant b) {
        return Duration.between(b, a).toNanos() / 3.6e12;
    }

    static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_EVEN).doubleValue();
    }
}
