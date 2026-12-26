package dev.blackmarlin.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.spi.Broadcast;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.args.ClientType;
import redis.clients.jedis.params.ClientKillParams;

class RedisTest {

    @Test
    void storesValuesWithExpiry() throws Exception {
        try (Redis redis = TestRedis.client()) {
            redis.set("greeting", "hello", Duration.ofMillis(300));
            assertEquals(Optional.of("hello"), redis.get("greeting"));
            Thread.sleep(400);
            assertEquals(Optional.empty(), redis.get("greeting"));
        }
    }

    @Test
    void claimsAndReplacesOnlyWhenTheyShould() {
        try (Redis redis = TestRedis.client()) {
            assertTrue(redis.setIfAbsent("lock", "a", Duration.ofMinutes(1)));
            assertFalse(redis.setIfAbsent("lock", "b", Duration.ofMinutes(1)));
            assertTrue(redis.replace("lock", "c", Duration.ofMinutes(1)));
            assertFalse(redis.replace("missing", "x", Duration.ofMinutes(1)));
            assertEquals(Optional.of("c"), redis.get("lock"));
            assertTrue(redis.delete("lock"));
            assertFalse(redis.delete("lock"));
        }
    }

    @Test
    void countsWithinAFixedWindow() throws Exception {
        try (Redis redis = TestRedis.client()) {
            assertEquals(1, redis.increment("hits", Duration.ofMillis(300)));
            assertEquals(2, redis.increment("hits", Duration.ofMillis(300)));
            assertTrue(redis.jedis().pttl(redis.key("hits")) <= 300);
            Thread.sleep(400);
            assertEquals(1, redis.increment("hits", Duration.ofMillis(300)));
        }
    }

    @Test
    void prefixesKeepAppsApart() {
        try (Redis shop = TestRedis.client("shop-" + System.nanoTime() + ":");
             Redis blog = TestRedis.client("blog-" + System.nanoTime() + ":")) {
            shop.set("k", "shop", Duration.ofMinutes(1));
            assertEquals(Optional.empty(), blog.get("k"));
            assertTrue(shop.jedis().exists(shop.key("k")));
            assertEquals(shop.key("k"), shop.eval("return KEYS[1]", List.of("k"), List.of()), "scripts get prefixed keys");
        }
    }

    @Test
    void broadcastsReachEveryInstanceWithTheSamePrefix() throws Exception {
        String prefix = "app-" + System.nanoTime() + ":";
        try (Redis first = TestRedis.client(prefix); Redis second = TestRedis.client(prefix);
             Redis otherApp = TestRedis.client("other-" + System.nanoTime() + ":")) {
            BlockingQueue<String> heard = new LinkedBlockingQueue<>();
            BlockingQueue<String> overheard = new LinkedBlockingQueue<>();
            second.subscribe("cache", message -> heard.add(message));
            otherApp.subscribe("cache", message -> overheard.add(message));
            awaitSubscribed(first, prefix + "*");

            first.publish("cache", "forget ada");
            assertEquals("forget ada", heard.poll(5, TimeUnit.SECONDS));
            first.publish("other-channel", "not for cache listeners");
            first.publish("cache", "forget bob");
            assertEquals("forget bob", heard.poll(5, TimeUnit.SECONDS));
            assertEquals(null, overheard.poll(200, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void listenersHearOfGapsAfterAReconnect() throws Exception {
        String prefix = "gap-" + System.nanoTime() + ":";
        try (Redis redis = TestRedis.client(prefix)) {
            BlockingQueue<String> events = new LinkedBlockingQueue<>();
            redis.subscribe("cache", new Broadcast.Listener() {
                @Override
                public void onMessage(String message) {
                    events.add(message);
                }

                @Override
                public void onGap() {
                    events.add("<gap>");
                }
            });
            awaitSubscribed(redis, prefix + "*");
            try (Jedis admin = new Jedis(java.net.URI.create(TestRedis.url()))) {
                admin.clientKill(new ClientKillParams().type(ClientType.PUBSUB));
            }
            assertEquals("<gap>", events.poll(10, TimeUnit.SECONDS));
            awaitSubscribed(redis, prefix + "*");
            redis.publish("cache", "after");
            assertEquals("after", events.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void anUnreachableRedisSaysWhatToDo() {
        try (Redis redis = Redis.builder().url("redis://127.0.0.1:1").timeout(Duration.ofMillis(300)).build()) {
            Redis.RedisException e = assertThrows(Redis.RedisException.class, redis::onStart);
            assertTrue(e.getMessage().contains("Can't reach Redis at redis://127.0.0.1:1"), e.getMessage());
            assertTrue(e.getMessage().contains("set REDIS_URL"), e.getMessage());
            assertTrue(!e.getMessage().contains(".."), "one full stop after the driver's reason: " + e.getMessage());
        }
    }

    @Test
    void refusesUrlsThatArentRedis() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> Redis.builder().url("http://user:secret@cache:6379").build());
        assertTrue(e.getMessage().contains("redis://host:6379"), e.getMessage());
        assertFalse(e.getMessage().contains("secret"), "the password stays out of messages: " + e.getMessage());
    }

    @Test
    void reportsHealth() {
        try (Redis redis = TestRedis.client()) {
            assertEquals("redis", redis.name());
            assertTrue(redis.check().isUp());
        }
    }

    /** Waits until Redis reports a pattern subscription, so a publish isn't sent before anyone listens. */
    static void awaitSubscribed(Redis redis, String pattern) throws InterruptedException {
        try (Jedis admin = new Jedis(java.net.URI.create(TestRedis.url()))) {
            for (int i = 0; i < 100; i++) {
                // Patterns are counted across all clients; each test's own prefix makes the publish check below exact.
                if (admin.pubsubNumPat() > 0 && redis.jedis().publish(pattern.replace("*", "probe"), "") > 0) {
                    return;
                }
                Thread.sleep(50);
            }
        }
        throw new AssertionError("no pattern subscription after 5 s");
    }

    @Test
    void aRotatedPasswordIsTriedThenUsedForNewConnections(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        try (Jedis admin = new Jedis(java.net.URI.create(TestRedis.url()))) {
            admin.aclSetUser("rotator", "reset", "on", ">pw-one", "~*", "&*", "+@all");
            java.nio.file.Files.createDirectories(dir.resolve("config"));
            java.nio.file.Path yml = dir.resolve("config/application.yml");
            String base = "marlin:\n  redis:\n    url: " + TestRedis.url() + "\n    username: rotator\n";
            java.nio.file.Files.writeString(yml, base + "    password: pw-one\n");
            var config = dev.blackmarlin.core.config.Config.load(dir, new String[0], java.util.Map.of(),
                RedisTest.class.getClassLoader());
            var reloader = new dev.blackmarlin.core.config.ConfigReloader(config, new dev.blackmarlin.core.inject.Container());
            try (Redis redis = Redis.builder().fromConfig(config).prefix("rotation-" + java.util.UUID.randomUUID() + ":").build()) {
                redis.set("k", "v", Duration.ofMinutes(1));

                admin.aclSetUser("rotator", ">pw-two");
                java.nio.file.Files.writeString(yml, base + "    password: pw-wrong\n");
                var refused = reloader.reload();
                assertTrue(refused.error().startsWith("The new marlin.redis.password didn't work: Redis at "), refused.error());
                assertTrue(refused.error().endsWith("Give the Redis user the new password first (ACL SETUSER), then change"
                    + " marlin.redis.password"), refused.error());

                java.nio.file.Files.writeString(yml, base + "    password: pw-two\n");
                var rotated = reloader.reload();
                assertTrue(rotated.applied(), rotated.error());
                assertEquals(java.util.List.of(), rotated.restartRequired());

                // The old password stops working and its connections are cut: the pool reconnects with the new one.
                admin.aclSetUser("rotator", "<pw-one");
                admin.clientKill(new ClientKillParams().user("rotator"));
                String value = null;
                for (int attempt = 0; attempt < 3 && value == null; attempt++) {
                    try {
                        value = redis.get("k").orElse(null);
                    } catch (Redis.RedisException brokenConnection) {
                        // A pooled connection the kill closed; the next one is new.
                    }
                }
                assertEquals("v", value);
            } finally {
                admin.aclDelUser("rotator");
            }
        }
    }
}
