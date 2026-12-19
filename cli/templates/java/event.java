package {{pkg}};

import dev.blackmarlin.kafka.Event;
import dev.blackmarlin.kafka.Key;
import java.util.UUID;

/**
 * Published to Kafka topic {{topic}} with {@code events.publish(new {{Name}}(...))}; a @Consumer
 * method takes it as a parameter. Events with the same @Key are consumed in the order they were
 * published, so make the key the id of what the event is about.
 */
@Event("{{topic}}")
public record {{Name}}(@Key UUID id) {
}
