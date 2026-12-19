package dev.blackmarlin.kafka;

import java.util.List;

/**
 * How one {@link Event} type is sent and read: generated as {@code <Type>_Event} for each
 * {@code @Event} record or sealed interface, and found with {@link java.util.ServiceLoader}.
 * Apps don't implement it.
 *
 * @param <T> the event type
 */
public interface EventType<T> {

    /** The topic. */
    String topic();

    /** The {@code @Event} type: a record, or a sealed interface. */
    Class<T> type();

    /** The records this type covers: the record itself, or each record a sealed interface permits. */
    List<Class<? extends T>> classes();

    /** The Kafka key from the {@link Key} component, or null when the record has none. */
    String key(T event);

    /** For a sealed interface, the record's simple name, sent in the {@code marlin-type} header; otherwise null. */
    String name(T event);

    /**
     * Reads an event from JSON.
     *
     * @param json the payload
     * @param name the {@code marlin-type} header, for a sealed interface; may be null
     * @throws RuntimeException when the payload can't be read as this type
     */
    T read(byte[] json, String name);

    /** Checks the event against its validation annotations; throws {@code ValidationException} when it breaks them. */
    void validate(T event);
}
