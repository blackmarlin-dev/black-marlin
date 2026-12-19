package dev.blackmarlin.kafka;

/** Kafka didn't take an event: the message says which topic and what to check. */
public class EventPublishException extends RuntimeException {

    public EventPublishException(String message, Throwable cause) {
        super(message, cause);
    }
}
