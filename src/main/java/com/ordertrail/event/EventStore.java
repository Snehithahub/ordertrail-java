package com.ordertrail.event;

import com.ordertrail.config.OrderTrailProperties;
import com.ordertrail.domain.EventType;
import com.ordertrail.domain.OrderSla;
import com.ordertrail.domain.TrackingEvent;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.PutRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/**
 * Tracking events and alerts in one DynamoDB table (single-table design):
 * <pre>
 *   pk = ORDER#&lt;order_id&gt;   sk = EVENT#&lt;event_id&gt;   one tracking event, full detail (source of truth)
 *   pk = ORDER#&lt;order_id&gt;   sk = SUMMARY            compact list of the order's events, read by the scan
 *   pk = ALERT#&lt;yyyy-mm-dd&gt; sk = ORDER#&lt;order_id&gt;   one alert raised by the SLA scan that day (TTL 30 days)
 * </pre>
 * An event is written in one transaction with its order's SUMMARY item. The Put is conditional
 * (attribute_not_exists), so a carrier retrying a webhook cannot create a duplicate, and the summary is only
 * appended to when the event is new. The scan then reads SUMMARY items with BatchGetItem, 100 per request.
 * Item layout matches the Python service, so both read the same table.
 */
@Component
public class EventStore {
    static final int BATCH_GET_MAX = 100;   // DynamoDB BatchGetItem limit
    static final int BATCH_WRITE_MAX = 25;  // DynamoDB BatchWriteItem limit
    static final long ALERT_TTL_SECONDS = 30L * 86_400;
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");

    private final DynamoDbClient ddb;
    private final String table;
    private final Semaphore inFlight;
    // Virtual threads: one cheap thread per DynamoDB call, with the semaphore capping concurrent requests.
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public EventStore(DynamoDbClient ddb, OrderTrailProperties props) {
        this.ddb = ddb;
        this.table = props.ddbTable();
        this.inFlight = new Semaphore(props.ddbParallelism());
    }

    public boolean ping() {
        return ddb.describeTable(b -> b.tableName(table)).table().tableStatus() == TableStatus.ACTIVE;
    }

    // ---- events ------------------------------------------------------------------------------

    public void putEvent(TrackingEvent e) {
        Map<String, AttributeValue> item = eventItem(e);
        TransactWriteItem put = TransactWriteItem.builder().put(p -> p.tableName(table).item(item)
                .conditionExpression("attribute_not_exists(pk)")).build();
        TransactWriteItem appendToSummary = TransactWriteItem.builder().update(u -> u.tableName(table)
                .key(Map.of("pk", s("ORDER#" + e.orderId()), "sk", s("SUMMARY")))
                .updateExpression("SET evts = list_append(if_not_exists(evts, :empty), :new)")
                .expressionAttributeValues(Map.of(":empty", AttributeValue.fromL(List.of()),
                        ":new", AttributeValue.fromL(List.of(summaryEntry(e)))))).build();
        try {
            ddb.transactWriteItems(b -> b.transactItems(put, appendToSummary));
        } catch (TransactionCanceledException ex) {
            List<CancellationReason> reasons = ex.cancellationReasons();
            if (reasons.isEmpty() || !"ConditionalCheckFailed".equals(reasons.getFirst().code())) throw ex;
            Map<String, AttributeValue> old = ddb.getItem(b -> b.tableName(table).consistentRead(true)
                    .key(Map.of("pk", item.get("pk"), "sk", item.get("sk")))).item();
            if (item.equals(old)) throw new DuplicateEventException(e.eventId());
            throw new ConflictingEventException(e.eventId());
        }
    }

    /** Full events for one order (Query on the partition). Used by GET /orders/{id}. */
    public List<TrackingEvent> eventsFor(String orderId) {
        QueryRequest q = QueryRequest.builder().tableName(table)
                .keyConditionExpression("pk = :pk AND begins_with(sk, :ev)")
                .expressionAttributeValues(Map.of(":pk", s("ORDER#" + orderId), ":ev", s("EVENT#"))).build();
        List<TrackingEvent> out = new ArrayList<>();
        ddb.queryPaginator(q).items().forEach(it -> out.add(eventFromItem(it)));
        return out;
    }

    /** SUMMARY items for many orders: BatchGetItem in chunks of 100, chunks in parallel. */
    public Map<String, List<TrackingEvent>> eventsForMany(List<String> orderIds) {
        List<List<String>> chunks = chunk(orderIds, BATCH_GET_MAX);
        Map<String, Map<String, AttributeValue>> found = new HashMap<>(orderIds.size() * 2);
        for (Map<String, Map<String, AttributeValue>> part : runAll(chunks, this::batchGetSummaries)) {
            found.putAll(part);
        }
        Map<String, List<TrackingEvent>> out = new LinkedHashMap<>(orderIds.size() * 2);
        for (String id : orderIds) out.put(id, eventsFromSummary(id, found.get(id)));
        return out;
    }

    private Map<String, Map<String, AttributeValue>> batchGetSummaries(List<String> orderIds) {
        List<Map<String, AttributeValue>> keys = orderIds.stream()
                .map(o -> Map.of("pk", s("ORDER#" + o), "sk", s("SUMMARY"))).toList();
        Map<String, KeysAndAttributes> request = Map.of(table, KeysAndAttributes.builder().keys(keys)
                .projectionExpression("pk, evts").build());
        Map<String, Map<String, AttributeValue>> out = new HashMap<>();
        for (int attempt = 0; attempt < 8; attempt++) {
            Map<String, KeysAndAttributes> req = request;
            BatchGetItemResponse resp = ddb.batchGetItem(b -> b.requestItems(req));
            for (Map<String, AttributeValue> it : resp.responses().getOrDefault(table, List.of())) {
                out.put(it.get("pk").s().substring("ORDER#".length()), it);
            }
            if (!resp.hasUnprocessedKeys() || resp.unprocessedKeys().isEmpty()) return out;
            // Partial result under throttling: retry only the unprocessed keys, with jittered backoff.
            request = resp.unprocessedKeys();
            backoff(attempt);
        }
        throw new IllegalStateException("BatchGetItem left " + request.get(table).keys().size() + " keys unprocessed");
    }

    // ---- alerts ------------------------------------------------------------------------------

    /** Upsert one alert per order per day; re-running a scan overwrites, never duplicates. */
    public int writeAlerts(LocalDate day, List<OrderSla> results) {
        String expires = Long.toString(Instant.now().getEpochSecond() + ALERT_TTL_SECONDS);
        List<WriteRequest> writes = new ArrayList<>(results.size());
        for (OrderSla r : results) {
            Map<String, AttributeValue> item = new HashMap<>();
            item.put("pk", s("ALERT#" + day));
            item.put("sk", s("ORDER#" + r.orderId()));
            item.put("status", s(r.status().value()));
            item.put("issues", AttributeValue.fromL(r.issues().stream().map(i -> s(i.value())).toList()));
            item.put("warehouse_id", s(r.warehouseId()));
            item.put("carrier_id", s(r.carrierId()));
            item.put("promised_by", s(iso(r.promisedBy())));
            item.put("expires_at", AttributeValue.fromN(expires));
            if (r.hoursLate() != null) item.put("hours_late", AttributeValue.fromN(Double.toString(r.hoursLate())));
            writes.add(WriteRequest.builder().putRequest(PutRequest.builder().item(item).build()).build());
        }
        runAll(chunk(writes, BATCH_WRITE_MAX), this::batchWrite);
        return writes.size();
    }

    private Void batchWrite(List<WriteRequest> writes) {
        Map<String, List<WriteRequest>> request = Map.of(table, writes);
        for (int attempt = 0; attempt < 8; attempt++) {
            Map<String, List<WriteRequest>> req = request;
            BatchWriteItemResponse resp = ddb.batchWriteItem(b -> b.requestItems(req));
            if (!resp.hasUnprocessedItems() || resp.unprocessedItems().isEmpty()) return null;
            request = resp.unprocessedItems();
            backoff(attempt);
        }
        throw new IllegalStateException("BatchWriteItem left items unprocessed");
    }

    public List<Map<String, Object>> alertsFor(LocalDate day) {
        QueryRequest q = QueryRequest.builder().tableName(table).keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", s("ALERT#" + day))).build();
        List<Map<String, Object>> out = new ArrayList<>();
        ddb.queryPaginator(q).items().forEach(it -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("order_id", it.get("sk").s().substring("ORDER#".length()));
            row.put("status", it.get("status").s());
            row.put("issues", it.get("issues").l().stream().map(AttributeValue::s).toList());
            row.put("warehouse_id", it.get("warehouse_id").s());
            row.put("carrier_id", it.get("carrier_id").s());
            row.put("promised_by", it.get("promised_by").s());
            if (it.containsKey("hours_late")) row.put("hours_late", Double.parseDouble(it.get("hours_late").n()));
            out.add(row);
        });
        return out;
    }

    /** Local setup and tests only. On AWS the table comes from Terraform. */
    public void createTableIfMissing() {
        try {
            ddb.createTable(b -> b.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(
                            AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                            AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                    .keySchema(
                            KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
            ddb.waiter().waitUntilTableExists(b -> b.tableName(table));
        } catch (ResourceInUseException alreadyThere) {
            // fine
        }
    }

    // ---- helpers -----------------------------------------------------------------------------

    private <T, R> List<R> runAll(List<T> chunks, Function<T, R> call) {
        List<Future<R>> futures = new ArrayList<>(chunks.size());
        for (T c : chunks) {
            futures.add(pool.submit(() -> {
                inFlight.acquire();
                try {
                    return call.apply(c);
                } finally {
                    inFlight.release();
                }
            }));
        }
        List<R> out = new ArrayList<>(chunks.size());
        try {
            for (Future<R> f : futures) out.add(f.get());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", ie);
        } catch (ExecutionException ee) {
            if (ee.getCause() instanceof RuntimeException re) throw re;
            throw new IllegalStateException(ee.getCause());
        }
        return out;
    }

    private static <T> List<List<T>> chunk(List<T> xs, int size) {
        List<List<T>> out = new ArrayList<>((xs.size() + size - 1) / size);
        for (int i = 0; i < xs.size(); i += size) out.add(xs.subList(i, Math.min(i + size, xs.size())));
        return out;
    }

    private static void backoff(int attempt) {
        long ms = (long) (Math.min(2000, 50L << attempt) * ThreadLocalRandom.current().nextDouble(0.5, 1.0));
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", ie);
        }
    }

    static AttributeValue s(String v) {
        return AttributeValue.fromS(v);
    }

    /** UTC ISO-8601 with a +00:00 offset (and microseconds only when non-zero), like Python's isoformat(). */
    static String iso(Instant t) {
        OffsetDateTime u = t.atOffset(ZoneOffset.UTC);
        String base = u.format(SECONDS);
        if (u.getNano() != 0) base += String.format(".%06d", u.getNano() / 1000);
        return base + "+00:00";
    }

    static Map<String, AttributeValue> eventItem(TrackingEvent e) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", s("ORDER#" + e.orderId()));
        item.put("sk", s("EVENT#" + e.eventId()));
        item.put("type", s(e.type().name()));
        item.put("at", s(iso(e.at().toInstant())));
        item.put("event_id", s(e.eventId()));
        item.put("order_id", s(e.orderId()));
        if (e.location() != null && !e.location().isEmpty()) item.put("location", s(e.location()));
        if (e.note() != null && !e.note().isEmpty()) item.put("note", s(e.note()));
        return item;
    }

    private static AttributeValue summaryEntry(TrackingEvent e) {
        return AttributeValue.fromM(Map.of("id", s(e.eventId()), "t", s(e.type().name()), "at", s(iso(e.at().toInstant()))));
    }

    static List<TrackingEvent> eventsFromSummary(String orderId, Map<String, AttributeValue> item) {
        if (item == null || !item.containsKey("evts")) return List.of();
        List<AttributeValue> evts = item.get("evts").l();
        List<TrackingEvent> out = new ArrayList<>(evts.size());
        for (AttributeValue x : evts) {
            Map<String, AttributeValue> m = x.m();
            out.add(TrackingEvent.of(m.get("id").s(), orderId, EventType.valueOf(m.get("t").s()),
                    OffsetDateTime.parse(m.get("at").s())));
        }
        return out;
    }

    private static TrackingEvent eventFromItem(Map<String, AttributeValue> it) {
        AttributeValue loc = it.get("location"), note = it.get("note");
        return new TrackingEvent(it.get("event_id").s(), it.get("order_id").s(), EventType.valueOf(it.get("type").s()),
                OffsetDateTime.parse(it.get("at").s()), loc == null ? null : loc.s(), note == null ? null : note.s());
    }
}
