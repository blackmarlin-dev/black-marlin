package com.example.eventsapi.orders.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.example.eventsapi.AppModule;
import com.example.eventsapi.orders.event.OrderPlaced;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.testing.TestApp;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

/**
 * Copied in by scripts/e2e-generated-app.sh: an event published through Events inside a
 * transaction goes through the outbox in Postgres and reaches the generated BillingConsumer on
 * Kafka in Docker, seen as the app's group committing past it. The AsyncAPI document lists the
 * topic and its consumer.
 */
class DeliveryTest {

    @Test
    void anEventPublishedInATransactionIsConsumed() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            String servers = app.app().config().getString("marlin.kafka.bootstrap-servers", "");
            Db db = app.get(Db.class);
            db.inTransaction(() -> {
                app.get(Events.class).publish(new OrderPlaced(UUID.randomUUID()));
                return null;
            });
            TopicPartition partition = new TopicPartition("order.placed", 0);
            try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", servers))) {
                long until = System.nanoTime() + 30_000_000_000L;
                while (System.nanoTime() < until) {
                    Map<TopicPartition, OffsetAndMetadata> committed =
                        admin.listConsumerGroupOffsets("events-api").partitionsToOffsetAndMetadata().get();
                    OffsetAndMetadata offset = committed.get(partition);
                    if (offset != null && offset.offset() >= 1) {
                        long left = db.queryOne("select count(*) from marlin_outbox", r -> r.getLong(1)).orElseThrow();
                        if (left != 0) {
                            fail(left + " events are still in the outbox after Kafka took them.");
                        }
                        return;
                    }
                    Thread.sleep(200);
                }
            }
            fail("BillingConsumer didn't consume order.placed within 30 s.");
        }
    }

    @Test
    void theAsyncApiDocumentListsTheTopicAndItsConsumer() {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.openapi.enabled", "true").start()) {
            var response = app.client().get("/asyncapi.json");
            assertEquals(200, response.status(), response.body());
            assertTrue(response.body().contains("\"asyncapi\":\"3.0.0\""), response.body());
            assertTrue(response.body().contains("\"address\":\"order.placed\""), response.body());
            assertTrue(response.body().contains("\"address\":\"order.placed.dlt\""), response.body());
            assertTrue(response.body().contains("receiveOrderPlaced_BillingConsumer_on"), response.body());
        }
    }
}
