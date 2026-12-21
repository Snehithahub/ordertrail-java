package com.ordertrail.ingest;

/** A Kafka message that can never succeed (bad JSON or failed validation): goes straight to the dead-letter topic. */
public class InvalidEventException extends RuntimeException {
    public InvalidEventException(String message) {
        super(message, null, false, false);
    }
}
