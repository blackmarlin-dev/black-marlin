package dev.blackmarlin.webhooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.webhooks.app.WebhooksTestModule;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The endpoints controller `marlin add webhooks` writes, on a database, delivering to a local receiver. */
class WebhookEndpointsTest {

    @Test
    void subscribersManageEndpointsAndSeeDeliveriesThroughTheController() throws Exception {
        try (Receiver receiver = new Receiver(); TestApp app = TestApp.builder(WebhooksTestModule.class).start()) {
            TestClient admin = app.client().as(TestUser.of("ops").roles("admin"));
            var created = admin.post("/webhooks/endpoints", Map.of("url", receiver.url("/hooks"), "events", List.of("order.*")));
            assertEquals(201, created.status(), created.body());
            Map<?, ?> body = created.json(Map.class);
            String secret = (String) body.get("secret");
            String id = (String) ((Map<?, ?>) body.get("endpoint")).get("id");

            var stored = app.get(Db.class).queryOne("select secret from marlin_webhook_endpoints where id = ?", row -> row.getBytes(1), id)
                .orElseThrow();
            assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains(secret.substring(6)), "kept encrypted");
            assertFalse(admin.get("/webhooks/endpoints").body().contains(secret), "listed without the secret");

            var paid = app.client().post("/orders/o-7/pay", Map.of());
            assertEquals(200, paid.status(), paid.body());
            List<?> ids = (List<?>) paid.json();
            assertEquals(1, ids.size());
            assertTrue(app.get(Queues.class).awaitIdle(Duration.ofSeconds(10)));
            Receiver.Received got = receiver.received().getFirst();
            assertTrue(StandardWebhooks.verify(secret, got.header(StandardWebhooks.ID), Long.parseLong(got.header(StandardWebhooks.TIMESTAMP)),
                got.body(), got.header(StandardWebhooks.SIGNATURE)));

            var listed = admin.get("/webhooks/endpoints/" + id + "/deliveries");
            assertEquals(200, listed.status(), listed.body());
            List<?> deliveries = (List<?>) listed.json();
            Map<?, ?> delivery = (Map<?, ?>) deliveries.getFirst();
            assertEquals("SUCCEEDED", delivery.get("status"));
            assertEquals("order.paid", delivery.get("event"));

            assertEquals(202, admin.post("/webhooks/deliveries/" + delivery.get("id") + "/redeliver", Map.of()).status());
            assertTrue(app.get(Queues.class).awaitIdle(Duration.ofSeconds(10)));
            assertEquals(2, receiver.received().size());

            var rotated = admin.post("/webhooks/endpoints/" + id + "/rotate-secret", Map.of()).json(Map.class);
            assertFalse(secret.equals(rotated.get("secret")));
            var off = admin.send("PATCH", "/webhooks/endpoints/" + id, Map.of("enabled", false)).json(Map.class);
            assertEquals(false, off.get("enabled"));
            assertEquals("Turned off by the subscriber.", off.get("disabledReason"));

            assertEquals(403, app.client().as(TestUser.of("someone")).get("/webhooks/endpoints").status());
            assertEquals(204, admin.delete("/webhooks/endpoints/" + id).status());
            assertEquals(404, admin.get("/webhooks/endpoints/" + id).status());
            assertEquals(0, app.get(Db.class).queryOne("select count(*) from marlin_webhook_deliveries", row -> row.getInt(1)).orElseThrow());
        }
    }

    @Test
    void theDevUiSeesEndpointsAndDeliveriesButNeverASecretOnlyInDev() throws Exception {
        try (Receiver receiver = new Receiver();
             TestApp app = TestApp.builder(WebhooksTestModule.class).property("marlin.dev.enabled", "true").start()) {
            TestClient admin = app.client().as(TestUser.of("ops").roles("admin"));
            String secret = (String) admin.post("/webhooks/endpoints", Map.of("url", receiver.url("/hooks"), "events", List.of("*")))
                .json(Map.class).get("secret");
            app.client().post("/orders/o-1/pay", Map.of());
            assertTrue(app.get(Queues.class).awaitIdle(Duration.ofSeconds(10)));

            var status = app.client().get("/_marlin/api/webhooks");
            assertEquals(200, status.status(), status.body());
            assertFalse(status.body().contains(secret.substring(6)), "no secret");
            Map<?, ?> body = status.json(Map.class);
            assertEquals(8, ((Number) body.get("attempts")).intValue());
            Map<?, ?> delivery = (Map<?, ?>) ((List<?>) body.get("deliveries")).getFirst();
            assertEquals("SUCCEEDED", delivery.get("status"));
            assertEquals(receiver.url("/hooks"), delivery.get("url"));
            assertEquals(1, ((List<?>) body.get("endpoints")).size());
        }
        try (TestApp app = TestApp.builder(WebhooksTestModule.class).start()) {
            assertEquals(404, app.client().get("/_marlin/api/webhooks").status());
        }
    }
}
