package com.ordertrail.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordertrail.domain.TrackingEvent;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Carriers that publish to Kafka instead of calling the webhook. Same validation and the same idempotent write,
 * so Kafka's at-least-once redelivery is harmless: a redelivered event is a DUPLICATE and is acknowledged.
 */
@Component
@ConditionalOnProperty(name = "ordertrail.kafka.enabled", havingValue = "true")
public class KafkaEventListener {
    private static final Logger log = LoggerFactory.getLogger(KafkaEventListener.class);

    private final ObjectMapper json;
    private final Validator validator;
    private final EventIngestService ingest;

    public KafkaEventListener(ObjectMapper json, Validator validator, EventIngestService ingest) {
        this.json = json;
        this.validator = validator;
        this.ingest = ingest;
    }

    @KafkaListener(topics = "${ordertrail.kafka.topic}", groupId = "ordertrail-ingest")
    public void onMessage(String payload) {
        TrackingEvent e;
        try {
            e = json.readValue(payload, TrackingEvent.class);
        } catch (JsonProcessingException x) {
            throw new InvalidEventException("unreadable event: " + x.getOriginalMessage());
        }
        Set<ConstraintViolation<TrackingEvent>> bad = validator.validate(e);
        if (!bad.isEmpty()) {
            throw new InvalidEventException(bad.stream().map(v -> v.getPropertyPath() + " " + v.getMessage())
                    .sorted().collect(Collectors.joining("; ")));
        }
        EventIngestService.Outcome out = ingest.ingest(e);
        log.debug("kafka event {} {}", e.eventId(), out);
    }
}
