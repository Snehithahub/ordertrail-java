package com.ordertrail.ingest;

import com.ordertrail.event.ConflictingEventException;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Failed records: transient errors (DynamoDB throttling, network) are retried with exponential backoff in the
 * consumer; records that can never succeed go to {@code <topic>.DLT} at once, so one bad message cannot block
 * its partition.
 */
@Configuration
@ConditionalOnProperty(name = "ordertrail.kafka.enabled", havingValue = "true")
public class KafkaIngestConfig {

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<?, ?> template) {
        ExponentialBackOff backOff = new ExponentialBackOff(200, 2.0);
        backOff.setMaxElapsedTime(5_000);
        // Explicit "<topic>.DLT" name; a negative partition lets the producer pick one, so the DLT may have fewer partitions.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, ex) -> new TopicPartition(record.topic() + ".DLT", -1));
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(InvalidEventException.class, EventIngestService.UnknownOrderException.class,
                ConflictingEventException.class);
        return handler;
    }
}
