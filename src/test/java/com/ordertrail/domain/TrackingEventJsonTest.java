package com.ordertrail.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.test.autoconfigure.json.JsonTest;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Uses the application's Jackson settings (snake_case, unknown fields rejected) from application.yml. */
@JsonTest
@ImportAutoConfiguration(ValidationAutoConfiguration.class)
class TrackingEventJsonTest {
    @Autowired
    ObjectMapper json;
    @Autowired
    Validator validator;

    static final String VALID = """
            {"event_id":"E-1","order_id":"ORD-1","type":"SHIPPED","at":"2026-12-20T10:00:00+05:30","location":"Hyderabad"}""";

    @Test
    void validEventParsesAndIsNormalisedToUtc() throws Exception {
        TrackingEvent e = json.readValue(VALID, TrackingEvent.class);
        assertThat(validator.validate(e)).isEmpty();
        assertThat(e.type()).isEqualTo(EventType.SHIPPED);
        assertThat(e.at().toInstant()).isEqualTo(Instant.parse("2026-12-20T04:30:00Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"at\":\"2026-12-20T10:00:00+05:30\"=>\"at\":\"2026-12-20T10:00:00\"",   // no UTC offset
            "\"type\":\"SHIPPED\"=>\"type\":\"TELEPORTED\"",                          // unknown type
            "\"location\"=>\"surprise\"",                                             // unknown field
    })
    void unreadableEventsAreRejected(String change) {
        String[] p = change.split("=>");
        assertThatThrownBy(() -> json.readValue(VALID.replace(p[0], p[1]), TrackingEvent.class))
                .isInstanceOf(com.fasterxml.jackson.core.JsonProcessingException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"event_id\":\"E-1\"=>\"event_id\":\"E 1;drop\"",        // characters outside the id pattern
            "\"order_id\":\"ORD-1\"=>\"order_id\":\"\"",              // empty id
            "\"type\":\"SHIPPED\",=>",                                // missing type
    })
    void invalidEventsFailValidation(String change) throws Exception {
        String[] p = change.split("=>", -1);
        TrackingEvent e = json.readValue(VALID.replace(p[0], p[1]), TrackingEvent.class);
        assertThat(validator.validate(e)).isNotEmpty();
    }
}
