package com.ordertrail.sla;

import com.ordertrail.domain.OrderSla;
import com.ordertrail.domain.SlaStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/** On-time rate and delivery-lateness percentiles per warehouse or carrier. */
public final class SlaSummary {

    public enum GroupBy {
        WAREHOUSE_ID("warehouse_id", OrderSla::warehouseId),
        CARRIER_ID("carrier_id", OrderSla::carrierId);

        public final String field;
        final Function<OrderSla, String> key;

        GroupBy(String field, Function<OrderSla, String> key) {
            this.field = field;
            this.key = key;
        }

        public static GroupBy fromField(String field) {
            for (GroupBy g : values()) if (g.field.equals(field)) return g;
            throw new IllegalArgumentException("group_by must be warehouse_id or carrier_id");
        }
    }

    private SlaSummary() {
    }

    public static List<Map<String, Object>> summarise(List<OrderSla> results, GroupBy by) {
        Map<String, List<OrderSla>> groups = new TreeMap<>();
        for (OrderSla r : results) groups.computeIfAbsent(by.key.apply(r), k -> new ArrayList<>()).add(r);

        List<Map<String, Object>> out = new ArrayList<>();
        groups.forEach((k, rs) -> {
            Map<String, Integer> counts = new TreeMap<>();
            for (OrderSla r : rs) counts.merge(r.status().value(), 1, Integer::sum);
            int onTime = counts.getOrDefault(SlaStatus.DELIVERED_ON_TIME.value(), 0);
            int delivered = onTime + counts.getOrDefault(SlaStatus.DELIVERED_LATE.value(), 0);
            double[] late = rs.stream()
                    .filter(r -> r.status() == SlaStatus.DELIVERED_LATE && r.hoursLate() != null && r.hoursLate() != 0)
                    .mapToDouble(OrderSla::hoursLate).sorted().toArray();
            Double p50 = null, p90 = null;
            if (late.length >= 2) {
                p50 = SlaRules.round2(decile(late, 5));
                p90 = SlaRules.round2(decile(late, 9));
            } else if (late.length == 1) {
                p50 = p90 = late[0];
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put(by.field, k);
            row.put("orders", rs.size());
            row.put("on_time_rate", delivered == 0 ? null
                    : java.math.BigDecimal.valueOf((double) onTime / delivered).setScale(4, java.math.RoundingMode.HALF_EVEN).doubleValue());
            row.put("late_hours_p50", p50);
            row.put("late_hours_p90", p90);
            row.put("counts", counts);
            row.put("orders_with_issues", rs.stream().filter(r -> !r.issues().isEmpty()).count());
            out.add(row);
        });
        return out;
    }

    /** i-th decile with linear interpolation, same as Python statistics.quantiles(n=10, method="inclusive"). */
    static double decile(double[] sorted, int i) {
        int n = 10, m = sorted.length - 1;
        int j = i * m / n, delta = i * m - j * n;
        return (sorted[j] * (n - delta) + sorted[j + 1] * delta) / n;
    }
}
