package com.ordertrail.event;

import com.ordertrail.config.OrderTrailProperties;
import com.ordertrail.domain.EventType;
import com.ordertrail.domain.TrackingEvent;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventStoreTest {
    static final OrderTrailProperties PROPS = new OrderTrailProperties("ap-south-1", "t", null, 4, 48, 0.8, 500, null,
            new OrderTrailProperties.Security(null, null, "ordertrail"), new OrderTrailProperties.Kafka(false, "x"));

    @Test
    void timestampsMatchPythonIsoformat() {
        assertThat(EventStore.iso(Instant.parse("2026-12-20T04:30:00Z"))).isEqualTo("2026-12-20T04:30:00+00:00");
        assertThat(EventStore.iso(Instant.parse("2026-12-20T04:30:00.123456Z"))).isEqualTo("2026-12-20T04:30:00.123456+00:00");
    }

    @Test
    void eventItemLayout() {
        TrackingEvent e = new TrackingEvent("E1", "O1", EventType.SHIPPED, OffsetDateTime.parse("2026-12-20T10:00:00+05:30"),
                "Hyderabad", null);
        Map<String, AttributeValue> item = EventStore.eventItem(e);
        assertThat(item.get("pk").s()).isEqualTo("ORDER#O1");
        assertThat(item.get("sk").s()).isEqualTo("EVENT#E1");
        assertThat(item.get("at").s()).isEqualTo("2026-12-20T04:30:00+00:00");
        assertThat(item).containsKey("location").doesNotContainKey("note");
    }

    @Test
    @SuppressWarnings("unchecked")
    void unprocessedKeysAreRetried() {
        DynamoDbClient ddb = mock(DynamoDbClient.class);
        Map<String, AttributeValue> keyO2 = Map.of("pk", AttributeValue.fromS("ORDER#O2"), "sk", AttributeValue.fromS("SUMMARY"));
        BatchGetItemResponse partial = BatchGetItemResponse.builder()
                .responses(Map.of("t", List.of(summary("O1"))))
                .unprocessedKeys(Map.of("t", KeysAndAttributes.builder().keys(List.of(keyO2)).build())).build();
        BatchGetItemResponse rest = BatchGetItemResponse.builder().responses(Map.of("t", List.of(summary("O2")))).build();
        List<BatchGetItemRequest> seen = new ArrayList<>();
        when(ddb.batchGetItem(any(Consumer.class))).thenAnswer(inv -> {
            BatchGetItemRequest.Builder b = BatchGetItemRequest.builder();
            ((Consumer<BatchGetItemRequest.Builder>) inv.getArgument(0)).accept(b);
            seen.add(b.build());
            return seen.size() == 1 ? partial : rest;
        });

        Map<String, List<TrackingEvent>> out = new EventStore(ddb, PROPS).eventsForMany(List.of("O1", "O2", "O3"));

        assertThat(out.get("O1")).hasSize(1);
        assertThat(out.get("O2")).hasSize(1);
        assertThat(out.get("O3")).isEmpty();                                  // never tracked: no SUMMARY item
        assertThat(seen.get(1).requestItems().get("t").keys()).containsExactly(keyO2);  // only the leftover key
        verify(ddb, times(2)).batchGetItem(any(Consumer.class));
    }

    private static Map<String, AttributeValue> summary(String orderId) {
        AttributeValue entry = AttributeValue.fromM(Map.of("id", AttributeValue.fromS(orderId + "-E"),
                "t", AttributeValue.fromS("SHIPPED"), "at", AttributeValue.fromS("2026-12-20T04:30:00+00:00")));
        return Map.of("pk", AttributeValue.fromS("ORDER#" + orderId), "evts", AttributeValue.fromL(List.of(entry)));
    }
}
