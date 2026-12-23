package dev.blackmarlin.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.RunningApp;
import dev.blackmarlin.core.http.EventChannels;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.ServerEvent;
import dev.blackmarlin.core.spi.Style;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TestEventsTest {

    public record Order(String name) {
    }

    /** The app under test: one stream route, registered as a style would. */
    public static final class Live {
        static final CountDownLatch LEFT = new CountDownLatch(1);
    }

    public static final class LiveStyle implements Style {
        @Override
        public String name() {
            return "test";
        }

        @Override
        public boolean supports(Class<?> root) {
            return root == Live.class;
        }

        @Override
        public void configure(Class<?> root, MarlinApp app) {
            app.route(HttpMethod.GET, "/orders/live", List.of(), ctx -> {
                if (ctx.query("bad", String.class) != null) {
                    ctx.status(400).json(Map.of("title", "bad"));
                    return;
                }
                ctx.events(events -> {
                    events.onClose(Live.LEFT::countDown);
                    events.send("resumed", events.lastEventId().orElse("none"));
                    events.subscribe("orders");
                });
            }, "test#live");
        }
    }

    @Test
    void readsEachEventAndLeavesWhenClosed() throws Exception {
        MarlinApp marlin = Marlin.create(Live.class, "--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=jdk", "--marlin.server.events.heartbeat=100ms");
        RunningApp app = marlin.listen();
        try {
            TestClient client = new TestClient(app.url(), null);
            EventChannels channels = marlin.container().get(EventChannels.class);
            try (TestEvents events = client.withHeader("Last-Event-ID", "7").events("/orders/live")) {
                assertEquals(200, events.status());
                assertEquals("7", events.next("resumed").data());
                channels.publish("orders", ServerEvent.of(new Order("Blue shoes")).name("placed").id("8"));
                TestEvents.Event placed = events.next();
                assertEquals("placed", placed.name());
                assertEquals("8", placed.id());
                assertEquals("Blue shoes", placed.data(Order.class).name());
                AssertionError none = assertThrows(AssertionError.class, () -> events.next(Duration.ofMillis(100)));
                assertTrue(none.getMessage().startsWith("No event on GET /orders/live within 100 ms."), none.getMessage());
            }
            assertTrue(Live.LEFT.await(5, TimeUnit.SECONDS), "closing leaves the stream");

            TestEvents refused = client.events("/orders/live?bad=1");
            assertEquals(400, refused.status());
            assertTrue(refused.body().contains("bad"), refused.body());
            AssertionError error = assertThrows(AssertionError.class, refused::next);
            assertTrue(error.getMessage().startsWith("GET /orders/live?bad=1 didn't open a stream: it answered 400"), error.getMessage());
        } finally {
            app.stop();
        }
    }
}
