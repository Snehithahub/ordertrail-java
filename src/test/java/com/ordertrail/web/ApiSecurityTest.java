package com.ordertrail.web;

import com.ordertrail.Tokens;
import com.ordertrail.config.SecurityConfig;
import com.ordertrail.event.EventStore;
import com.ordertrail.ingest.EventIngestService;
import com.ordertrail.order.OrderService;
import com.ordertrail.scan.ScanService;
import com.ordertrail.sla.SlaRules;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import com.ordertrail.config.OrderTrailProperties;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Duration;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Web layer only (services mocked): who may call what, and how bad input is answered. */
@WebMvcTest(OrderTrailController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class, RequestIdFilter.class})
@TestPropertySource(properties = "ordertrail.security.jwt-secret=" + Tokens.SECRET)
class ApiSecurityTest {
    static final String EVENT = """
            {"event_id":"E-1","order_id":"ORD-1","type":"SHIPPED","at":"2026-12-20T10:00:00+05:30"}""";

    @TestConfiguration
    @EnableConfigurationProperties(OrderTrailProperties.class)
    static class Props {
    }

    @Autowired
    MockMvc mvc;
    @MockitoBean
    OrderService orders;
    @MockitoBean
    EventStore events;
    @MockitoBean
    EventIngestService ingest;
    @MockitoBean
    ScanService scans;
    @MockitoBean
    SlaRules rules;
    @MockitoBean
    JdbcTemplate jdbc;
    @MockitoBean
    Clock clock;

    @Test
    void healthIsPublicAndDoesNotTouchDatabases() throws Exception {
        mvc.perform(get("/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ok"));
        verify(jdbc, never()).queryForObject(any(String.class), any(Class.class));
    }

    @Test
    void noTokenIs401() throws Exception {
        mvc.perform(post("/events").contentType(MediaType.APPLICATION_JSON).content(EVENT))
                .andExpect(status().isUnauthorized()).andExpect(header().exists("WWW-Authenticate"));
        verify(ingest, never()).ingest(any());
    }

    @Test
    void wrongScopeIs403() throws Exception {
        mvc.perform(post("/events").header("Authorization", Tokens.bearer("orders:read"))
                .contentType(MediaType.APPLICATION_JSON).content(EVENT)).andExpect(status().isForbidden());
        mvc.perform(post("/scans").header("Authorization", Tokens.bearer("events:write"))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
    }

    @Test
    void rightScopeIsAccepted() throws Exception {
        when(ingest.ingest(any())).thenReturn(EventIngestService.Outcome.CREATED);
        mvc.perform(post("/events").header("Authorization", Tokens.bearer("events:write"))
                        .contentType(MediaType.APPLICATION_JSON).content(EVENT))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("created"));
    }

    @Test
    void expiredWrongAudienceAndForgedTokensAre401() throws Exception {
        String expired = Tokens.sign("events:write", "ordertrail", Duration.ofMinutes(-5), Tokens.SECRET);
        String otherAudience = Tokens.sign("events:write", "billing", Duration.ofMinutes(5), Tokens.SECRET);
        String forged = Tokens.sign("events:write", "ordertrail", Duration.ofMinutes(5),
                "some-other-secret-some-other-secret-0123456789");
        for (String t : new String[]{expired, otherAudience, forged}) {
            mvc.perform(post("/events").header("Authorization", "Bearer " + t)
                    .contentType(MediaType.APPLICATION_JSON).content(EVENT)).andExpect(status().isUnauthorized());
        }
        verify(ingest, never()).ingest(any());
    }

    @Test
    void unknownEndpointIsDenied() throws Exception {
        mvc.perform(get("/admin").header("Authorization", Tokens.bearer("orders:read events:write scans:run")))
                .andExpect(status().isForbidden());
    }

    @Test
    void invalidBodiesAre400WithoutEchoingInput() throws Exception {
        String auth = Tokens.bearer("events:write");
        mvc.perform(post("/events").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(EVENT.replace("+05:30", "")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/events").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(EVENT.replace("E-1", "E 1<script>")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors[0]").value(
                        org.hamcrest.Matchers.startsWith("eventId")));
    }

    @Test
    void scanWindowIsChecked() throws Exception {
        String auth = Tokens.bearer("scans:run");
        mvc.perform(post("/scans").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"created_from\":\"2026-12-10T00:00:00Z\",\"created_to\":\"2026-12-01T00:00:00Z\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/scans").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"created_from\":\"2026-10-01T00:00:00Z\",\"created_to\":\"2026-12-01T00:00:00Z\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("window can be at most 31 days"));
    }

    @Test
    void requestIdIsEchoedOrGenerated() throws Exception {
        mvc.perform(get("/health").header("X-Request-Id", "abc-123")).andExpect(header().string("X-Request-Id", "abc-123"));
        mvc.perform(get("/health").header("X-Request-Id", "bad\nid")).andExpect(header().string("X-Request-Id",
                org.hamcrest.Matchers.matchesPattern("^[0-9a-f]{12}$")));
    }
}
