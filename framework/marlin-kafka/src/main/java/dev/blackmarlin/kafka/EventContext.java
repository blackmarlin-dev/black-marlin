package dev.blackmarlin.kafka;

import java.time.Instant;
import java.util.Map;

/**
 * Where a consumed event came from. Take it as a {@link Consumer} method's second parameter.
 *
 * @param topic     the topic
 * @param partition the partition
 * @param offset    the offset in the partition
 * @param key       the Kafka key, or null
 * @param headers   the headers, as text
 * @param timestamp when the event was published
 * @param attempt   1 for the first try, 2 for the first retry, and so on
 */
public record EventContext(String topic, int partition, long offset, String key, Map<String, String> headers,
                           Instant timestamp, int attempt) {

    public EventContext {
        headers = Map.copyOf(headers);
    }

    /** {@code topic/partition/offset}: unique per event, for handlers that remember what they've done. */
    public String id() {
        return topic + "/" + partition + "/" + offset;
    }

    /** The tenant the event was published for (the {@code marlin-tenant} header), or null. */
    public String tenant() {
        return headers.get(Kafka.TENANT_HEADER);
    }
}
