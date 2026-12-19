package {{pkg}};

{{eventImport}}import dev.blackmarlin.kafka.Consumer;
import dev.blackmarlin.kafka.EventContext;

/**
 * Consumes {{Event}} from Kafka. An event can arrive more than once, so handling it twice must be
 * safe (context.id() is unique per event). Throwing retries it after a backoff, then sends it to
 * the dead-letter topic.
 */
public class {{Name}}Consumer {

    @Consumer
    public void on({{Event}} event, EventContext context) {
    }
}
