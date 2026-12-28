package dev.blackmarlin.webhooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.queue.Queues;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Outgoing webhooks: who gets an event, signatures, retries, turning endpoints off and rotation (ADR 0060). */
class WebhooksTest {

    private final List<Queues> started = new ArrayList<>();
    private final List<Receiver> receivers = new ArrayList<>();
    private final TestClock clock = new TestClock();
    private final AtomicReference<String> tenant = new AtomicReference<>("");

    @AfterEach
    void stop() {
        started.forEach(Queues::onStop);
        receivers.forEach(Receiver::close);
    }

    static Config config(String... args) {
        List<String> all = new ArrayList<>(List.of("--profile=test"));
        all.addAll(List.of(args));
        return Config.load(Path.of("build/no-config"), all.toArray(String[]::new), Map.of(), WebhooksTest.class.getClassLoader());
    }

    private Webhooks webhooks(String... args) {
        Config config = config(args);
        Queues queues = Queues.builder().fromConfig(config).build();
        Webhooks webhooks = Webhooks.builder(new InMemoryWebhookStore(), queues).fromConfig(config).clock(clock).tenant(tenant::get)
            .build();
        queues.attach(List.of(), null);
        queues.onStart();
        started.add(queues);
        return webhooks;
    }

    private Receiver receiver() throws Exception {
        Receiver r = new Receiver();
        receivers.add(r);
        return r;
    }

    private void idle() throws InterruptedException {
        for (Queues q : started) {
            assertTrue(q.awaitIdle(Duration.ofSeconds(10)));
        }
    }

    private static WebhookDelivery delivery(Webhooks webhooks, String id) {
        return webhooks.store().delivery(id).orElseThrow();
    }

    @Test
    void anEventGoesSignedToEveryEndpointThatReceivesIt() throws Exception {
        Receiver r = receiver();
        Webhooks webhooks = webhooks();
        var orders = webhooks.create(new WebhookEndpoint.New(r.url("/orders"), List.of("order.*"), "Orders"));
        var users = webhooks.create(new WebhookEndpoint.New(r.url("/users"), List.of("user.created"), null));
        var all = webhooks.create(new WebhookEndpoint.New(r.url("/all"), List.of("*"), null));
        assertTrue(orders.secret().startsWith("whsec_"));
        assertFalse(orders.toString().contains(orders.secret()), "the secret stays out of logs");

        List<String> ids = webhooks.send("order.paid", Map.of("order", "o-1", "total", 4200));
        assertEquals(2, ids.size(), "order.* and * receive it; user.created doesn't");
        idle();

        assertEquals(0, r.at("/users").size());
        for (var pair : List.of(Map.entry("/orders", orders.secret()), Map.entry("/all", all.secret()))) {
            Receiver.Received got = r.at(pair.getKey()).getFirst();
            assertEquals("application/json", got.header("Content-Type"));
            String id = got.header(StandardWebhooks.ID);
            assertTrue(ids.contains(id));
            long timestamp = Long.parseLong(got.header(StandardWebhooks.TIMESTAMP));
            assertEquals(clock.instant().getEpochSecond(), timestamp);
            assertTrue(StandardWebhooks.verify(pair.getValue(), id, timestamp, got.body(), got.header(StandardWebhooks.SIGNATURE)));
            assertFalse(StandardWebhooks.verify(users.secret(), id, timestamp, got.body(), got.header(StandardWebhooks.SIGNATURE)));
            Map<?, ?> body = (Map<?, ?>) Json.parse(got.text());
            assertEquals("order.paid", body.get("type"));
            assertEquals(clock.instant().toString(), body.get("timestamp"));
            assertEquals("o-1", ((Map<?, ?>) body.get("data")).get("order"));

            WebhookDelivery d = delivery(webhooks, id);
            assertEquals(WebhookDelivery.Status.SUCCEEDED, d.status());
            assertEquals(1, d.attempts());
            assertEquals(200, d.responseStatus());
            assertEquals("status 200", d.responseBody());
        }
        assertEquals(1, webhooks.send("invoice.sent", Map.of()).size(), "only * receives it");
        assertThrows(IllegalArgumentException.class, () -> webhooks.send("Order Paid", Map.of()));
    }

    @Test
    void aDeliveryCarriesTheTraceTheEventWasSentIn() throws Exception {
        Receiver r = receiver();
        Webhooks webhooks = webhooks();
        webhooks.create(new WebhookEndpoint.New(r.url("/orders"), List.of("order.*"), null));
        dev.blackmarlin.core.tracing.TraceContext trace = dev.blackmarlin.core.tracing.TraceContext.continued(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", null).orElseThrow();
        dev.blackmarlin.core.tracing.TraceContext.runIn(trace, () -> webhooks.send("order.paid", Map.of("order", "o-1")));
        idle();

        String traceparent = r.at("/orders").getFirst().header("traceparent");
        assertTrue(traceparent.startsWith("00-" + trace.traceId() + "-"), traceparent);
        assertFalse(traceparent.contains(trace.spanId()), "the delivery is its own span: " + traceparent);
    }

    @Test
    void aFailingDeliveryIsRetriedAndAnEndpointThatKeepsFailingIsTurnedOff() throws Exception {
        Receiver r = receiver().answer(500);
        Webhooks webhooks = webhooks("--marlin.webhooks.attempts=3", "--marlin.webhooks.disable-after=2");
        var endpoint = webhooks.create(new WebhookEndpoint.New(r.url("/hook"), List.of("order.paid"), null));

        String retried = webhooks.send("order.paid", Map.of("n", 1)).getFirst();
        idle();
        WebhookDelivery d = delivery(webhooks, retried);
        assertEquals(WebhookDelivery.Status.SUCCEEDED, d.status(), "the second attempt got 200");
        assertEquals(2, d.attempts());
        List<Receiver.Received> both = r.received();
        assertEquals(both.get(0).header(StandardWebhooks.ID), both.get(1).header(StandardWebhooks.ID), "same webhook-id on each attempt");

        r.otherwise(503);
        String first = webhooks.send("order.paid", Map.of("n", 2)).getFirst();
        idle();
        WebhookDelivery failed = delivery(webhooks, first);
        assertEquals(WebhookDelivery.Status.FAILED, failed.status());
        assertEquals(3, failed.attempts());
        assertEquals("The endpoint answered 503.", failed.error());
        assertEquals(1, webhooks.endpoint(endpoint.endpoint().id()).orElseThrow().failures());
        assertTrue(webhooks.endpoint(endpoint.endpoint().id()).orElseThrow().enabled(), "one failed delivery isn't enough");

        webhooks.send("order.paid", Map.of("n", 3));
        idle();
        WebhookEndpoint off = webhooks.endpoint(endpoint.endpoint().id()).orElseThrow();
        assertFalse(off.enabled());
        assertEquals("2 deliveries in a row failed every attempt.", off.disabledReason());
        assertEquals(List.of(), webhooks.send("order.paid", Map.of("n", 4)), "a turned-off endpoint gets nothing");

        var conflict = assertThrows(HttpStatusException.class, () -> webhooks.redeliver(first));
        assertEquals(409, conflict.status());

        r.otherwise(200);
        WebhookEndpoint on = webhooks.update(off.id(), new WebhookEndpoint.Change(null, null, null, true));
        assertTrue(on.enabled());
        assertEquals(0, on.failures());
        assertNull(on.disabledReason());

        int before = r.received().size();
        WebhookDelivery again = webhooks.redeliver(first);
        assertEquals(WebhookDelivery.Status.PENDING, again.status());
        idle();
        assertEquals(WebhookDelivery.Status.SUCCEEDED, delivery(webhooks, first).status());
        assertEquals(4, delivery(webhooks, first).attempts());
        assertEquals(first, r.received().get(before).header(StandardWebhooks.ID), "a redelivery keeps its webhook-id");
    }

    @Test
    void anEndpointThatAnswersGoneIsTurnedOffAtOnce() throws Exception {
        Receiver r = receiver().otherwise(410);
        Webhooks webhooks = webhooks();
        var endpoint = webhooks.create(new WebhookEndpoint.New(r.url("/old"), List.of("*"), null));
        String id = webhooks.send("order.paid", Map.of()).getFirst();
        idle();
        assertEquals(1, r.received().size(), "not retried");
        assertEquals(WebhookDelivery.Status.FAILED, delivery(webhooks, id).status());
        WebhookEndpoint off = webhooks.endpoint(endpoint.endpoint().id()).orElseThrow();
        assertFalse(off.enabled());
        assertEquals("The endpoint answered 410 Gone.", off.disabledReason());
    }

    @Test
    void aRotatedSecretSignsAlongsideTheOldOneUntilTheOverlapEnds() throws Exception {
        Receiver r = receiver();
        Webhooks webhooks = webhooks("--marlin.webhooks.rotation-overlap=PT1H");
        var created = webhooks.create(new WebhookEndpoint.New(r.url("/hook"), List.of("*"), null));
        var rotated = webhooks.rotateSecret(created.endpoint().id());
        assertFalse(rotated.secret().equals(created.secret()));

        webhooks.send("order.paid", Map.of());
        idle();
        Receiver.Received during = r.received().getLast();
        String signature = during.header(StandardWebhooks.SIGNATURE);
        assertEquals(2, signature.split(" ").length);
        long ts = Long.parseLong(during.header(StandardWebhooks.TIMESTAMP));
        String id = during.header(StandardWebhooks.ID);
        assertTrue(StandardWebhooks.verify(created.secret(), id, ts, during.body(), signature));
        assertTrue(StandardWebhooks.verify(rotated.secret(), id, ts, during.body(), signature));

        clock.advance(Duration.ofHours(2));
        webhooks.send("order.paid", Map.of());
        idle();
        Receiver.Received after = r.received().getLast();
        long ts2 = Long.parseLong(after.header(StandardWebhooks.TIMESTAMP));
        String id2 = after.header(StandardWebhooks.ID);
        assertFalse(StandardWebhooks.verify(created.secret(), id2, ts2, after.body(), after.header(StandardWebhooks.SIGNATURE)));
        assertTrue(StandardWebhooks.verify(rotated.secret(), id2, ts2, after.body(), after.header(StandardWebhooks.SIGNATURE)));
    }

    @Test
    void eachTenantSeesAndReceivesOnlyItsOwnEndpoints() throws Exception {
        Receiver r = receiver();
        Webhooks webhooks = webhooks();
        tenant.set("acme");
        var acme = webhooks.create(new WebhookEndpoint.New(r.url("/acme"), List.of("*"), null));
        tenant.set("globex");
        webhooks.create(new WebhookEndpoint.New(r.url("/globex"), List.of("*"), null));

        assertEquals(1, webhooks.endpoints().size());
        assertTrue(webhooks.endpoint(acme.endpoint().id()).isEmpty(), "another tenant's endpoint isn't found");
        assertEquals(404, assertThrows(HttpStatusException.class, () -> webhooks.rotateSecret(acme.endpoint().id())).status());
        assertFalse(webhooks.delete(acme.endpoint().id()));

        String id = webhooks.send("order.paid", Map.of()).getFirst();
        idle();
        assertEquals(List.of("/globex"), r.received().stream().map(Receiver.Received::path).toList());
        tenant.set("acme");
        assertEquals(404, assertThrows(HttpStatusException.class, () -> webhooks.redeliver(id)).status());
    }

    @Test
    void urlsAndEventsAreCheckedWhenAnEndpointIsAdded() {
        Webhooks webhooks = webhooks();
        var noEvents = assertThrows(HttpStatusException.class,
            () -> webhooks.create(new WebhookEndpoint.New("https://example.com/h", List.of(), null)));
        assertEquals(400, noEvents.status());
        assertTrue(noEvents.getMessage().contains("[\"order.*\"]"), noEvents.getMessage());
        assertEquals(400, assertThrows(HttpStatusException.class,
            () -> webhooks.create(new WebhookEndpoint.New("https://example.com/h", List.of("Order Paid"), null))).status());
        assertEquals(400, assertThrows(HttpStatusException.class,
            () -> webhooks.create(new WebhookEndpoint.New("ftp://example.com/h", List.of("*"), null))).status());
        assertEquals(400, assertThrows(HttpStatusException.class,
            () -> webhooks.create(new WebhookEndpoint.New("https://user:pw@example.com/h", List.of("*"), null))).status());
    }

    @Test
    void outsideDevAndTestEndpointsNeedHttpsAndAPublicAddress() {
        // No profile: as in prod.
        Config prod = Config.load(Path.of("build/no-config"), new String[0], Map.of(), getClass().getClassLoader());
        Webhooks webhooks = Webhooks.builder(new InMemoryWebhookStore(), Queues.builder().build()).fromConfig(prod).build();
        for (String url : List.of("http://example.com/h", "https://127.0.0.1/h", "https://10.1.2.3/h", "https://169.254.169.254/latest",
            "https://[::1]/h", "https://[::ffff:192.168.0.1]/h", "https://[fd00::1]/h", "https://100.64.0.1/h", "https://0.0.0.0/h")) {
            var refused = assertThrows(HttpStatusException.class, () -> webhooks.create(new WebhookEndpoint.New(url, List.of("*"), null)),
                url);
            assertEquals(400, refused.status());
            assertTrue(refused.getMessage().contains("https://") || refused.getMessage().contains("private network"),
                refused.getMessage());
        }
        assertNull(Addresses.problem("https://93.184.215.14/hooks", true, false, false), "a public address is fine");
    }

    @Test
    void settingsThatCantWorkFailAtStartupNamingTheSetting() {
        var e = assertThrows(IllegalStateException.class, () -> webhooks("--marlin.webhooks.backoff=sometimes"));
        assertTrue(e.getMessage().startsWith("marlin.webhooks.backoff: "), e.getMessage());
        var attempts = assertThrows(IllegalStateException.class, () -> webhooks("--marlin.webhooks.attempts=0"));
        assertTrue(attempts.getMessage().contains("marlin.webhooks.attempts"), attempts.getMessage());
    }
}
