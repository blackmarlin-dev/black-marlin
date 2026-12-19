package com.example.eventsapi.orders.consumer;

import static org.junit.jupiter.api.Assertions.fail;

import com.example.eventsapi.AppModule;
import com.example.eventsapi.orders.event.OrderPlaced;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.testing.TestApp;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

/**
 * Copied in by scripts/e2e-generated-app.sh: an event published through Events reaches the
 * generated BillingConsumer on Kafka in Docker, seen as the app's group committing past it.
 */
class DeliveryTest {

    @Test
    void anEventPublishedToKafkaIsConsumed() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            String servers = app.app().config().getString("marlin.kafka.bootstrap-servers", "");
            app.get(Events.class).publish(new OrderPlaced(UUID.randomUUID()));
            TopicPartition partition = new TopicPartition("order.placed", 0);
            try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", servers))) {
                long until = System.nanoTime() + 30_000_000_000L;
                while (System.nanoTime() < until) {
                    Map<TopicPartition, OffsetAndMetadata> committed =
                        admin.listConsumerGroupOffsets("events-api").partitionsToOffsetAndMetadata().get();
                    OffsetAndMetadata offset = committed.get(partition);
                    if (offset != null && offset.offset() >= 1) {
                        return;
                    }
                    Thread.sleep(200);
                }
            }
            fail("BillingConsumer didn't consume order.placed within 30 s.");
        }
    }
}
