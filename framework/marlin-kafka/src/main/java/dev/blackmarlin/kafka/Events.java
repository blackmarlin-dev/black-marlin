package dev.blackmarlin.kafka;

/**
 * Publishes {@link Event}s. Inject it where events happen; {@code KafkaModule} provides it:
 *
 * <pre>{@code
 * events.publish(new OrderPlaced(order.id(), order.customerId(), order.total()));
 * }</pre>
 *
 * <p>The topic and key come from the event's type. Outside a transaction it's sent now, and
 * {@code publish} returns once Kafka has it. Tests can use marlin-testing's {@code TestEvents}
 * instead, which keeps what's published.
 */
public interface Events {

    /**
     * Publishes an event.
     *
     * @param event an instance of an {@link Event} record
     * @throws IllegalArgumentException when its type has no {@code @Event}
     * @throws EventPublishException    when Kafka didn't take it in time
     */
    void publish(Object event);
}
