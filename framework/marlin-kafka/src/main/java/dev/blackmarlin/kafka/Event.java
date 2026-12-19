package dev.blackmarlin.kafka;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Names the Kafka topic a record is published to. The record is the topic's payload type, in
 * this app and in every app that consumes it:
 *
 * <pre>{@code
 * @Event("orders.placed")
 * public record OrderPlaced(@Key UUID orderId, String customerId, BigDecimal total) {}
 * }</pre>
 *
 * <p>On a sealed interface, every permitted record goes to the one topic, and consumers take the
 * interface. The build generates {@code OrderPlaced_Event}, which {@link Events} and consumers use
 * to send and read it, with no reflection.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Event {

    /** The topic: letters, digits, '.', '_' and '-', up to 249 characters. */
    String value();
}
