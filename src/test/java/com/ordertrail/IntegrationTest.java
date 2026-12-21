package com.ordertrail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordertrail.domain.OrderRow;
import com.ordertrail.domain.TrackingEvent;
import com.ordertrail.event.EventStore;
import com.ordertrail.scan.ScanService;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The whole service against real PostgreSQL, DynamoDB Local and Kafka containers, with real signed tokens. */
@Testcontainers
@SpringBootTest(properties = {"ordertrail.security.jwt-secret=" + Tokens.SECRET, "ordertrail.kafka.enabled=true",
        "ordertrail.scan-page-size=50", "ordertrail.ddb-table=ordertrail-it"})
@AutoConfigureMockMvc
class IntegrationTest {
    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine").withInitScript("schema.sql");
    @Container
    static final GenericContainer<?> DDB = new GenericContainer<>("amazon/dynamodb-local:2.5.4")
            .withCommand("-jar", "DynamoDBLocal.jar", "-inMemory", "-sharedDb").withExposedPorts(8000);
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("ordertrail.ddb-endpoint", () -> "http://" + DDB.getHost() + ":" + DDB.getMappedPort(8000));
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    EventStore events;
    @Autowired
    ScanService scans;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    ObjectMapper json;

    static final String WRITE = Tokens.bearer("orders:write events:write");
    static final String READ = Tokens.bearer("orders:read");
    static final String SCAN = Tokens.bearer("scans:run");

    @BeforeAll
    static void schema(@Autowired EventStore events, @Autowired JdbcTemplate jdbc) {
        events.createTableIfMissing();
        jdbc.update("INSERT INTO warehouses VALUES ('WH-HYD','Hyderabad'),('WH-BLR','Bengaluru') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO carriers VALUES ('C-FAST','Fast',48),('C-STD','Standard',96) ON CONFLICT DO NOTHING");
    }

    // ---- helpers -----------------------------------------------------------------------------

    static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    ResultActions createOrder(String orderId, String wh, String carrier, Instant createdAt) throws Exception {
        return mvc.perform(post("/orders").header("Authorization", WRITE).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"order_id":"%s","customer_id":"CUST-1","warehouse_id":"%s","carrier_id":"%s","amount_paise":49900,"created_at":"%s"}"""
                        .formatted(orderId, wh, carrier, createdAt)));
    }

    ResultActions postEvent(String eventId, String orderId, String type, Instant at, String location) throws Exception {
        return mvc.perform(post("/events").header("Authorization", WRITE).contentType(MediaType.APPLICATION_JSON)
                .content(eventJson(eventId, orderId, type, at, location)));
    }

    static String eventJson(String eventId, String orderId, String type, Instant at, String location) {
        return """
                {"event_id":"%s","order_id":"%s","type":"%s","at":"%s","location":"%s"}"""
                .formatted(eventId, orderId, type, at, location);
    }

    // ---- tests -------------------------------------------------------------------------------

    @Test
    void readyChecksBothStores() throws Exception {
        mvc.perform(get("/ready")).andExpect(status().isOk())
                .andExpect(jsonPath("$.checks.postgres").value("ok")).andExpect(jsonPath("$.checks.dynamodb").value("ok"));
    }

    @Test
    void orderCreationValidatesReferencesAndDerivesPromise() throws Exception {
        String oid = id("ORD");
        Instant created = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        createOrder(oid, "WH-HYD", "C-STD", created).andExpect(status().isCreated())
                .andExpect(jsonPath("$.promised_by").value(created.plus(Duration.ofHours(96)).toString()));
        createOrder(oid, "WH-HYD", "C-STD", created).andExpect(status().isConflict());
        createOrder(id("ORD"), "WH-NOPE", "C-STD", created).andExpect(status().isUnprocessableEntity());
        createOrder(id("ORD"), "WH-HYD", "C-NOPE", created).andExpect(status().isUnprocessableEntity());
    }

    @Test
    void eventLifecycleIsIdempotent() throws Exception {
        String oid = id("ORD");
        Instant created = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        createOrder(oid, "WH-HYD", "C-FAST", created).andExpect(status().isCreated());
        Instant at = created.plus(1, ChronoUnit.HOURS);

        postEvent("E1-" + oid, oid, "SHIPPED", at, "Hyderabad").andExpect(status().isCreated());
        postEvent("E1-" + oid, oid, "SHIPPED", at, "Hyderabad").andExpect(status().isOk())   // carrier retry
                .andExpect(jsonPath("$.status").value("duplicate"));
        postEvent("E1-" + oid, oid, "DELIVERED", at, "Hyderabad").andExpect(status().isConflict());
        postEvent("E2-" + oid, "ORD-DOES-NOT-EXIST", "SHIPPED", at, "x").andExpect(status().isNotFound());

        // Neither the retry nor the conflicting write touched the SUMMARY item (transaction cancelled as a whole).
        assertThat(events.eventsForMany(List.of(oid)).get(oid)).hasSize(1);

        mvc.perform(get("/orders/" + oid).header("Authorization", READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.events.length()").value(1))
                .andExpect(jsonPath("$.events[0].location").value("Hyderabad"))
                .andExpect(jsonPath("$.sla.status").value("on_track"));
    }

    @Test
    void batchGetSummariesMatchPerOrderQuery() throws Exception {
        String oid = id("ORD");
        Instant created = Instant.now().minus(30, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        createOrder(oid, "WH-BLR", "C-FAST", created).andExpect(status().isCreated());
        String[] types = {"PICKED", "SHIPPED", "IN_TRANSIT", "OUT_FOR_DELIVERY"};
        for (int i = 0; i < types.length; i++) {
            postEvent("E" + i + "-" + oid, oid, types[i], created.plus(i + 1, ChronoUnit.HOURS), "BLR").andExpect(status().isCreated());
        }
        List<String> viaQuery = events.eventsFor(oid).stream().map(e -> e.eventId() + e.type() + e.at().toInstant()).sorted().toList();
        List<String> viaBatch = events.eventsForMany(List.of(oid)).get(oid).stream()
                .map(e -> e.eventId() + e.type() + e.at().toInstant()).sorted().toList();
        assertThat(viaBatch).hasSize(4).isEqualTo(viaQuery);
    }

    @Test
    void keysetPaginationReturnsEveryOrderOnceAndSkipsCancelled() throws Exception {
        // 237 orders in their own window; many share a created_at, so the order_id tie-breaker matters.
        Instant base = Instant.parse("2025-03-01T00:00:00Z");
        String run = UUID.randomUUID().toString().substring(0, 6);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 237; i++) {
            Instant c = base.plus(i / 5, ChronoUnit.MINUTES);
            rows.add(new Object[]{"K" + run + "-" + i, "CUST", i % 3 == 0 ? "WH-BLR" : "WH-HYD", "C-FAST", 100,
                    Timestamp.from(c), Timestamp.from(c.plus(48, ChronoUnit.HOURS))});
        }
        jdbc.batchUpdate("INSERT INTO orders (order_id, customer_id, warehouse_id, carrier_id, amount_paise, created_at, promised_by) "
                + "VALUES (?,?,?,?,?,?,?)", rows);
        Instant from = base, to = base.plus(1, ChronoUnit.DAYS);

        List<String> seen = new ArrayList<>();
        int[] pages = {0};
        scans.forEachPage(from, to, null, page -> {
            pages[0]++;
            page.stream().map(OrderRow::orderId).forEach(seen::add);
        });
        assertThat(seen).hasSize(237).doesNotHaveDuplicates();
        assertThat(pages[0]).isEqualTo(5);   // page size 50

        List<String> blr = new ArrayList<>();
        scans.forEachPage(from, to, "WH-BLR", page -> page.forEach(o -> blr.add(o.orderId())));
        assertThat(blr).hasSize(79);

        mvc.perform(post("/orders/K" + run + "-0/cancel").header("Authorization", WRITE)).andExpect(status().isOk());
        Set<String> after = new HashSet<>();
        scans.forEachPage(from, to, null, page -> page.forEach(o -> after.add(o.orderId())));
        assertThat(after).hasSize(236).doesNotContain("K" + run + "-0");
    }

    @Test
    void scanWritesAlertsOncePerOrderPerDay() throws Exception {
        // Two orders in a window of their own: one breached (no events, promise passed), one delivered on time.
        Instant now = Instant.now();
        Instant created = now.minus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String breached = id("SCAN"), fine = id("SCAN");
        createOrder(breached, "WH-HYD", "C-FAST", created).andExpect(status().isCreated());
        createOrder(fine, "WH-HYD", "C-FAST", created.plusSeconds(1)).andExpect(status().isCreated());
        postEvent("D-" + fine, fine, "DELIVERED", created.plus(20, ChronoUnit.HOURS), "HYD").andExpect(status().isCreated());

        String body = """
                {"created_from":"%s","created_to":"%s","write_alerts":%s}""";
        String window = body.formatted(created.minusSeconds(1), created.plusSeconds(2), "false");
        mvc.perform(post("/scans").header("Authorization", SCAN).contentType(MediaType.APPLICATION_JSON).content(window))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orders").value(2))
                .andExpect(jsonPath("$.alerts").value(1)).andExpect(jsonPath("$.alerts_written").value(0));   // dry run

        window = body.formatted(created.minusSeconds(1), created.plusSeconds(2), "true");
        for (int i = 0; i < 2; i++) {   // re-running overwrites, never duplicates
            mvc.perform(post("/scans").header("Authorization", SCAN).contentType(MediaType.APPLICATION_JSON).content(window))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.alerts_written").value(1));
        }
        JsonNode alerts = json.readTree(mvc.perform(get("/alerts").header("Authorization", READ))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("alerts");
        List<String> mine = new ArrayList<>();
        alerts.forEach(a -> {
            String o = a.get("order_id").asText();
            if (o.equals(breached) || o.equals(fine)) mine.add(o + ":" + a.get("status").asText());
        });
        assertThat(mine).containsExactly(breached + ":breached");

        mvc.perform(get("/reports/sla").header("Authorization", READ)
                        .param("created_from", created.minusSeconds(1).toString()).param("created_to", created.plusSeconds(2).toString())
                        .param("group_by", "carrier_id"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].carrier_id").value("C-FAST"))
                .andExpect(jsonPath("$.rows[0].on_time_rate").value(1.0));
    }

    @Test
    void kafkaEventsAreIngestedAndPoisonMessagesGoToDeadLetterTopic() throws Exception {
        String oid = id("KAF");
        Instant created = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        createOrder(oid, "WH-HYD", "C-FAST", created).andExpect(status().isCreated());
        String good = eventJson("KE1-" + oid, oid, "SHIPPED", created.plus(1, ChronoUnit.HOURS), "HYD");

        kafka.send("tracking-events", oid, good);
        kafka.send("tracking-events", oid, good);                                  // at-least-once redelivery
        kafka.send("tracking-events", oid, "{not json");                           // poison: unreadable
        kafka.send("tracking-events", oid, good.replace(oid, "ORD-UNKNOWN"));      // poison: no such order

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(events.eventsFor(oid)).extracting(TrackingEvent::eventId).containsExactly("KE1-" + oid));

        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "dlt-check-" + oid);
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p, new StringDeserializer(), new StringDeserializer())) {
            c.subscribe(List.of("tracking-events.DLT"));
            List<String> dead = new ArrayList<>();
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(500))) {
                    if (oid.equals(r.key())) dead.add(r.value());
                }
                assertThat(dead).hasSize(2);
            });
            assertThat(dead).anyMatch(v -> v.equals("{not json")).anyMatch(v -> v.contains("ORD-UNKNOWN"));
        }
    }
}
