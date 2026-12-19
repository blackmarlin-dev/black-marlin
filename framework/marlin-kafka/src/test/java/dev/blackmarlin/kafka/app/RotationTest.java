package dev.blackmarlin.kafka.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigReloader;
import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.kafka.Consumers;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.testcontainers.KafkaTestResource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.MemberDescription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A config reload changes marlin.kafka.properties.*: tried on Kafka first, then used by new clients. */
class RotationTest {

    @Test
    void newClientPropertiesAreTriedThenUsedByTheProducerAndConsumers(@TempDir Path dir) throws Exception {
        String servers = KafkaTestResource.bootstrapServers(KafkaTestResource.DEFAULT_IMAGE);
        String group = "rotation-" + UUID.randomUUID();
        Files.createDirectories(dir.resolve("config"));
        Path yml = dir.resolve("config/application.yml");
        String base = "marlin:\n  kafka:\n    bootstrap-servers: " + servers + "\n    group-id: " + group
            + "\n    create-topics: true\n    send-timeout: 3s\n    properties:\n";
        Files.writeString(yml, base + "      client.id: rotation-one\n");
        Config config = Config.load(dir, new String[0], Map.of(), RotationTest.class.getClassLoader());
        ConfigReloader reloader = new ConfigReloader(config, new Container());

        BlockingQueue<OrderPlaced> seen = new LinkedBlockingQueue<>();
        Kafka kafka = Kafka.builder().fromConfig(config).classLoader(RotationTest.class.getClassLoader()).build();
        kafka.attach(List.of(new Consumers.Definition<>(OrderPlaced_Event.TYPE, "", (event, context) -> seen.add(event),
            "RotationTest#on", 1, 1)), List.of(), null);
        kafka.onStart();
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", servers))) {
            assertEquals(Set.of("rotation-one-test.orders.placed-0"), members(admin, group, "rotation-one"));
            OrderPlaced first = new OrderPlaced(UUID.randomUUID(), "ada", 100);
            kafka.publish(first);
            assertTrue(waitFor(seen, first), "the consumer saw the event before the reload");

            // Settings the broker refuses (it speaks plaintext, not SASL): nothing changes.
            Files.writeString(yml, base + "      client.id: rotation-one\n      security.protocol: SASL_PLAINTEXT\n"
                + "      sasl.mechanism: PLAIN\n      sasl.jaas.config: org.apache.kafka.common.security.plain.PlainLoginModule"
                + " required username=\"app\" password=\"new\";\n");
            var refused = reloader.reload();
            assertTrue(refused.error().startsWith("The new marlin.kafka.properties."), refused.error());
            assertTrue(refused.error().contains("didn't work: Kafka at " + servers + " refused them (Unexpected handshake request with client mechanism"
                + " PLAIN, enabled mechanisms are [])."),
                refused.error());
            assertTrue(refused.error().endsWith("Give the Kafka user the new credentials first (for SCRAM, kafka-configs --alter"
                + " --add-config), then change marlin.kafka.properties."), refused.error());
            OrderPlaced second = new OrderPlaced(UUID.randomUUID(), "grace", 200);
            kafka.publish(second);
            assertTrue(waitFor(seen, second), "the old clients still work after a refused reload");

            Files.writeString(yml, base + "      client.id: rotation-two\n");
            var rotated = reloader.reload();
            assertTrue(rotated.applied(), rotated.error());
            assertEquals(List.of(), rotated.restartRequired(), "client properties change without a restart");
            assertEquals(Set.of("rotation-two-test.orders.placed-0"), members(admin, group, "rotation-two"),
                "the consumer reconnected with the new settings");
            OrderPlaced third = new OrderPlaced(UUID.randomUUID(), "linus", 300);
            kafka.publish(third);
            assertTrue(waitFor(seen, third), "the new producer and consumer carry events");
        } finally {
            kafka.onStop();
        }
    }

    /** The group's members' client ids, once they all start with {@code prefix}, within 30 seconds. */
    private static Set<String> members(Admin admin, String group, String prefix) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        Set<String> ids = Set.of();
        while (System.nanoTime() < until) {
            ids = admin.describeConsumerGroups(List.of(group)).all().get(10, TimeUnit.SECONDS).get(group).members().stream()
                .map(MemberDescription::clientId).collect(Collectors.toSet());
            if (!ids.isEmpty() && ids.stream().allMatch(id -> id.startsWith(prefix))) {
                return ids;
            }
            Thread.sleep(200);
        }
        return ids;
    }

    private static boolean waitFor(BlockingQueue<OrderPlaced> seen, OrderPlaced event) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < until) {
            if (event.equals(seen.poll(200, TimeUnit.MILLISECONDS))) {
                return true;
            }
        }
        return false;
    }
}
