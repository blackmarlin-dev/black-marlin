package dev.blackmarlin.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

/** The memory store: the least recently read entry goes first, and entries expire. */
class InMemoryCacheStoreTest {

    private static final TypeReference<String> TEXT = new TypeReference<>() {};

    @Test
    void theLeastRecentlyReadEntryIsDroppedWhenFull() {
        InMemoryCacheStore store = new InMemoryCacheStore(cache -> 2, Clock.systemUTC());
        store.put("c", "a", "A", Duration.ofMinutes(1), TEXT);
        store.put("c", "b", "B", Duration.ofMinutes(1), TEXT);
        store.get("c", "a", TEXT);
        store.put("c", "d", "D", Duration.ofMinutes(1), TEXT);
        assertEquals(2, store.size("c"));
        assertEquals(Optional.of("A"), store.get("c", "a", TEXT));
        assertEquals(Optional.empty(), store.get("c", "b", TEXT), "b was read least recently");
    }

    @Test
    void entriesExpireAfterTheirTtl() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        InMemoryCacheStore store = new InMemoryCacheStore(cache -> 100, clock);
        store.put("c", "a", "A", Duration.ofSeconds(30), TEXT);
        now.set(now.get().plusSeconds(29));
        assertEquals(Optional.of("A"), store.get("c", "a", TEXT));
        now.set(now.get().plusSeconds(2));
        assertEquals(Optional.empty(), store.get("c", "a", TEXT));
    }

    @Test
    void eachStoredValueHasItsOwnVersion() {
        InMemoryCacheStore store = new InMemoryCacheStore();
        store.put("c", "k", "one", Duration.ofMinutes(1), TEXT);
        String first = store.getVersioned("c", "k", TEXT).orElseThrow().version();
        assertEquals(first, store.getVersioned("c", "k", TEXT).orElseThrow().version(), "reading doesn't change it");
        store.put("c", "k", "one", Duration.ofMinutes(1), TEXT);
        String second = store.getVersioned("c", "k", TEXT).orElseThrow().version();
        org.junit.jupiter.api.Assertions.assertNotEquals(first, second, "storing again does, even the same value");
        InMemoryCacheStore other = new InMemoryCacheStore();
        other.put("c", "k", "one", Duration.ofMinutes(1), TEXT);
        org.junit.jupiter.api.Assertions.assertNotEquals(first, other.getVersioned("c", "k", TEXT).orElseThrow().version(),
            "another store's first value has another version");
        org.junit.jupiter.api.Assertions.assertTrue(second.matches("[a-z0-9]+\\.[a-z0-9]+"), second);
    }
}
