package dev.blackmarlin.kafka.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.validation.ValidationException;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.testing.TestApp;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Events published, consumed, retried and dead-lettered on a real Kafka (marlin-testcontainers). */
class KafkaAppTest {

    private static TestApp app;
    private static Events events;
    private static Billing billing;

    @BeforeAll
    static void start() {
        app = TestApp.start(AppModule.class);
        events = app.get(Events.class);
        billing = app.get(Billing.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    /** The next thing a consumer saw that matches, within 30 seconds. */
    private static Billing.Seen next(java.util.function.Predicate<Billing.Seen> matching) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        List<Billing.Seen> others = new java.util.ArrayList<>();
        try {
            while (System.nanoTime() < until) {
                Billing.Seen s = billing.seen.poll(200, TimeUnit.MILLISECONDS);
                if (s != null && matching.test(s)) {
                    return s;
                }
                if (s != null) {
                    others.add(s);
                }
            }
        } finally {
            billing.seen.addAll(others);
        }
        throw new AssertionError("No consumer saw a matching event within 30 s.");
    }

    @Test
    void aConsumerContinuesTheTraceTheEventWasPublishedIn() throws Exception {
        dev.blackmarlin.core.tracing.TraceContext trace = dev.blackmarlin.core.tracing.TraceContext.continued(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", null).orElseThrow();
        UUID id = UUID.randomUUID();
        dev.blackmarlin.core.tracing.TraceContext.runIn(trace, () -> {
            events.publish(new OrderPlaced(id, "ada", 1250));
            return null;
        });
        Billing.Seen seen = next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        assertEquals(trace.traceparent(), seen.context().headers().get("traceparent"));
        assertEquals(trace.traceId(), seen.trace().traceId(), "the consumer runs in the publisher's trace");
        assertEquals(trace.spanId(), seen.trace().parentId(), "as a new span under the publisher's");
    }

    @Test
    void aPublishedEventReachesItsConsumer() throws Exception {
        UUID id = UUID.randomUUID();
        events.publish(new OrderPlaced(id, "ada", 1250));
        Billing.Seen seen = next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        assertEquals(new OrderPlaced(id, "ada", 1250), seen.event());
        assertEquals("test.orders.placed", seen.context().topic());
        assertEquals(id.toString(), seen.context().key(), "the @Key component is the Kafka key");
        assertEquals(1, seen.context().attempt());
    }

    @Test
    void aSealedInterfaceCarriesEachRecordOnOneTopic() throws Exception {
        String parcel = "P-" + UUID.randomUUID();
        events.publish(new Shipment.Sent(parcel, "DHL"));
        events.publish(new Shipment.Delivered(parcel));
        Billing.Seen sent = next(s -> s.event() instanceof Shipment.Sent x && x.parcel().equals(parcel));
        Billing.Seen delivered = next(s -> s.event() instanceof Shipment.Delivered x && x.parcel().equals(parcel));
        assertEquals("Sent", sent.context().headers().get(Kafka.TYPE_HEADER));
        assertTrue(delivered.context().offset() > sent.context().offset(), "one key, one partition, in order");
    }

    @Test
    void aFailingConsumerIsRetried() throws Exception {
        UUID id = UUID.randomUUID();
        events.publish(new OrderPlaced(id, "flaky", 1));
        Billing.Seen seen = next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        assertEquals(3, seen.context().attempt(), "it worked on the third attempt");
    }

    @Test
    void anEventThatKeepsFailingGoesToTheDeadLetterTopic() throws Exception {
        UUID id = UUID.randomUUID();
        events.publish(new OrderPlaced(id, "broken", 1));
        ConsumerRecord<String, byte[]> letter = deadLetter(id.toString());
        assertEquals("3", header(letter, Kafka.ATTEMPTS_HEADER));
        assertEquals("test.orders.placed", header(letter, Kafka.ORIGINAL_TOPIC_HEADER));
        assertTrue(header(letter, Kafka.ERROR_HEADER).contains("billing is down for broken"), header(letter, Kafka.ERROR_HEADER));
        assertEquals(new OrderPlaced(id, "broken", 1), Json.read(letter.value(), OrderPlaced.class));
    }

    @Test
    void aNotRetryableFailureGoesToTheDeadLetterTopicAtOnce() throws Exception {
        UUID id = UUID.randomUUID();
        events.publish(new OrderPlaced(id, "gone", 1));
        ConsumerRecord<String, byte[]> letter = deadLetter(id.toString());
        assertEquals("1", header(letter, Kafka.ATTEMPTS_HEADER), "no retries for a @NotRetryable exception");
        assertTrue(header(letter, Kafka.ERROR_HEADER).contains("customer gone was deleted"), header(letter, Kafka.ERROR_HEADER));
    }

    @Test
    void anInvalidEventGoesToTheDeadLetterTopicAtOnce() throws Exception {
        UUID id = UUID.randomUUID();
        // Published by something other than Events, which would have refused it.
        try (KafkaProducer<String, byte[]> raw = new KafkaProducer<>(Map.of("bootstrap.servers", servers()),
            new StringSerializer(), new ByteArraySerializer())) {
            raw.send(new ProducerRecord<>("test.orders.placed", id.toString(),
                ("{\"orderId\":\"" + id + "\",\"customer\":\"\",\"cents\":5}").getBytes(StandardCharsets.UTF_8))).get();
        }
        ConsumerRecord<String, byte[]> letter = deadLetter(id.toString());
        assertEquals("1", header(letter, Kafka.ATTEMPTS_HEADER));
        assertTrue(header(letter, Kafka.ERROR_HEADER).contains("couldn't be read as OrderPlaced"), header(letter, Kafka.ERROR_HEADER));
    }

    @Test
    void theConsumerRunsForTheTenantThatPublished() throws Exception {
        UUID id = UUID.randomUUID();
        app.get(TestScope.class).runIn("tenant:acme", () -> {
            events.publish(new OrderPlaced(id, "grace", 7));
            return null;
        });
        Billing.Seen seen = next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        assertEquals("acme", seen.context().tenant());
        assertEquals("tenant:acme", seen.tenant(), "the handler ran inside the tenant's scope");
    }

    @Test
    void publishRefusesWhatIsntAnEventOrBreaksValidation() {
        IllegalArgumentException notEvent = assertThrows(IllegalArgumentException.class, () -> events.publish("hello"));
        assertTrue(notEvent.getMessage().contains("java.lang.String isn't an event"), notEvent.getMessage());
        assertThrows(ValidationException.class, () -> events.publish(new OrderPlaced(UUID.randomUUID(), " ", 1)));
    }

    private static String servers() {
        return app.app().config().getString("marlin.kafka.bootstrap-servers", "");
    }

    /** The dead letter for {@code key}, read from the start of the .dlt topic. */
    private static ConsumerRecord<String, byte[]> deadLetter(String key) {
        Map<String, Object> props = new HashMap<>();
        props.put("bootstrap.servers", servers());
        props.put("group.id", "dlt-reader-" + UUID.randomUUID());
        props.put("auto.offset.reset", "earliest");
        try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(props, new StringDeserializer(), new ByteArrayDeserializer())) {
            c.subscribe(List.of("test.orders.placed" + Kafka.DEAD_LETTER_SUFFIX));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < until) {
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        return r;
                    }
                }
            }
        }
        throw new AssertionError("No dead letter for " + key + " within 30 s.");
    }

    private static String header(ConsumerRecord<String, byte[]> r, String name) {
        var h = r.headers().lastHeader(name);
        assertNotNull(h, "header " + name);
        return new String(h.value(), StandardCharsets.UTF_8);
    }
}
