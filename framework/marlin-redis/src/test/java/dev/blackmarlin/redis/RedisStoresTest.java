package dev.blackmarlin.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.IdempotencyStore;
import dev.blackmarlin.core.http.RateLimitStore;
import dev.blackmarlin.security.ApiKeys;
import dev.blackmarlin.security.Session;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The stores as two instances of an app see them: same Redis, same prefix. */
class RedisStoresTest {

    @Test
    void anIdempotencyKeyClaimedOnOneInstanceIsSeenOnAnother() {
        String prefix = "idem-" + System.nanoTime() + ":";
        try (Redis a = TestRedis.client(prefix); Redis b = TestRedis.client(prefix)) {
            IdempotencyStore first = new RedisIdempotencyStore(a);
            IdempotencyStore second = new RedisIdempotencyStore(b);
            String key = "ada\nPOST /orders\nkey-1";

            assertInstanceOf(IdempotencyStore.Claimed.class, first.claim(key, "fp", Duration.ofMinutes(1)));
            assertInstanceOf(IdempotencyStore.InProgress.class, second.claim(key, "fp", Duration.ofMinutes(1)));
            assertInstanceOf(IdempotencyStore.Mismatch.class, second.claim(key, "other", Duration.ofMinutes(1)));

            first.complete(key, new IdempotencyStore.StoredResponse(201, Map.of("Content-Type", "application/json"),
                "{\"id\":7}".getBytes()), Duration.ofMinutes(1));
            IdempotencyStore.Completed done = assertInstanceOf(IdempotencyStore.Completed.class,
                second.claim(key, "fp", Duration.ofMinutes(1)));
            assertEquals(201, done.response().status());
            assertEquals("application/json", done.response().headers().get("Content-Type"));
            assertArrayEquals("{\"id\":7}".getBytes(), done.response().body());
            assertTrue(a.jedis().keys(prefix + "idempotency:*").stream().allMatch(k -> k.length() == prefix.length() + 76),
                "keys are hashed, not the caller and key in the clear");
        }
    }

    @Test
    void rateLimitCountsAreSharedAndSlideIntoTheNextWindow() {
        String prefix = "rate-" + System.nanoTime() + ":";
        Instant start = Instant.ofEpochMilli(1_800_000_000_000L - 1_800_000_000_000L % 60_000);
        try (Redis a = TestRedis.client(prefix); Redis b = TestRedis.client(prefix)) {
            RateLimitStore first = new RedisRateLimitStore(a, Clock.fixed(start.plusSeconds(10), ZoneOffset.UTC));
            RateLimitStore second = new RedisRateLimitStore(b, Clock.fixed(start.plusSeconds(20), ZoneOffset.UTC));
            Duration minute = Duration.ofMinutes(1);
            first.hit("POST /sign-in\nip:203.0.113.7", minute);
            RateLimitStore.Counts counts = second.hit("POST /sign-in\nip:203.0.113.7", minute);
            assertEquals(new RateLimitStore.Counts(2, 0, Duration.ofSeconds(20)), counts);
            assertEquals(1, second.hit("POST /sign-in\nip:198.51.100.1", minute).current(), "callers are counted apart");

            RateLimitStore later = new RedisRateLimitStore(a, Clock.fixed(start.plusSeconds(75), ZoneOffset.UTC));
            assertEquals(new RateLimitStore.Counts(1, 2, Duration.ofSeconds(15)), later.hit("POST /sign-in\nip:203.0.113.7", minute));
            long ttl = a.jedis().pttl(a.jedis().keys(prefix + "ratelimit:*").iterator().next());
            assertTrue(ttl > 0 && ttl <= 120_000, "counts expire after two windows: " + ttl);
            assertTrue(a.jedis().keys(prefix + "ratelimit:*").stream().noneMatch(k -> k.contains("203.0.113.7")),
                "keys are hashed, not the caller's address in the clear");
        }
    }

    @Test
    void aReleasedKeyCanBeClaimedAgain() {
        try (Redis redis = TestRedis.client()) {
            IdempotencyStore store = new RedisIdempotencyStore(redis);
            store.claim("k", "fp", Duration.ofMinutes(1));
            store.release("k");
            assertInstanceOf(IdempotencyStore.Claimed.class, store.claim("k", "fp", Duration.ofMinutes(1)));
        }
    }

    @Test
    void sessionsAreSharedAndEndTogether() {
        String prefix = "sess-" + System.nanoTime() + ":";
        try (Redis a = TestRedis.client(prefix); Redis b = TestRedis.client(prefix)) {
            RedisSessionStore first = new RedisSessionStore(a);
            RedisSessionStore second = new RedisSessionStore(b);
            Session laptop = session("laptop", "ada", Duration.ofMinutes(30));
            Session phone = session("phone", "ada", Duration.ofMinutes(30));
            Session other = session("other", "bob", Duration.ofMinutes(30));
            first.save(laptop);
            first.save(phone);
            first.save(other);

            Session found = second.find(laptop.idHash()).orElseThrow();
            assertEquals("ada", found.subject());
            assertEquals(Set.of("EDITOR"), found.roles());
            assertEquals(laptop.csrfToken(), found.csrfToken());
            assertEquals(laptop.expiresAt().toEpochMilli(), found.expiresAt().toEpochMilli());

            Instant later = Instant.now().plusSeconds(60);
            second.touch(laptop.idHash(), later, later.plus(Duration.ofMinutes(30)));
            assertEquals(later.toEpochMilli(), first.find(laptop.idHash()).orElseThrow().lastSeenAt().toEpochMilli());

            assertEquals(2, second.deleteAllFor("ada"));
            assertEquals(Optional.empty(), first.find(laptop.idHash()));
            assertEquals(Optional.empty(), first.find(phone.idHash()));
            assertTrue(first.find(other.idHash()).isPresent());
        }
    }

    @Test
    void aTouchAfterSignOutDoesntBringTheSessionBack() {
        try (Redis redis = TestRedis.client()) {
            RedisSessionStore store = new RedisSessionStore(redis);
            Session s = session("s", "ada", Duration.ofMinutes(30));
            store.save(s);
            Session seen = store.find(s.idHash()).orElseThrow();
            store.delete(s.idHash());
            // A request that read the session before the sign-out now records its activity.
            Instant now = Instant.now();
            store.touch(s.idHash(), now, now.plusSeconds(600));
            assertEquals(Optional.empty(), store.find(seen.idHash()));
        }
    }

    @Test
    void sessionsExpireInRedis() throws Exception {
        try (Redis redis = TestRedis.client()) {
            RedisSessionStore store = new RedisSessionStore(redis);
            Session s = session("short", "ada", Duration.ofMillis(300));
            store.save(s);
            assertTrue(store.find(s.idHash()).isPresent());
            Thread.sleep(400);
            assertEquals(Optional.empty(), store.find(s.idHash()));
        }
    }

    private static Session session(String id, String subject, Duration ttl) {
        Instant now = Instant.now();
        return new Session(ApiKeys.hash(id + System.nanoTime()), subject, Set.of("EDITOR"), Set.of("notes:write"),
            "csrf-" + id, now, now, now.plus(ttl));
    }
}
