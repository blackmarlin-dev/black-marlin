package dev.blackmarlin.kafka;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The component of an {@link Event} record that becomes the Kafka key. Events with the same key go
 * to the same partition, so consumers see them in the order they were published. Use a String,
 * UUID, number or enum, such as the id of the order the event is about.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD, ElementType.METHOD})
public @interface Key {
}
