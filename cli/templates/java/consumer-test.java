package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

{{imports}}import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.TestEvents;
import dev.blackmarlin.testing.TestApp;
import org.junit.jupiter.api.Test;

/** Hands {{Name}}Consumer an event without a broker: TestEvents keeps what's published and delivers it. */
class {{Name}}ConsumerTest {

    @Test
    void handles{{EventSimple}}() throws Exception {
        TestEvents events = new TestEvents();
        try (TestApp app = TestApp.builder(AppModule.class)
                 // TestEvents stands in for Kafka, so no broker is started in Docker.
                 .property("marlin.test.kafka.enabled", "false")
                 .override(Events.class, events)
                 .start()) {
            events.publish(new {{Sample}});
            assertEquals(1, events.deliver());
        }
    }
}
