package dev.blackmarlin.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Broadcast;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

/** Caches without an app: evictions on other instances, and values loaded while an eviction happened. */
class CachesTest {

    private static Caches started() {
        Caches caches = new Caches();
        caches.start(Config.load(Path.of("build/no-config"), new String[0], Map.of(), CachesTest.class.getClassLoader()),
            () -> null, List.of(), null);
        return caches;
    }

    @Test
    void anEvictionReachesEveryInstance() {
        Broadcast shared = Broadcast.local();
        Caches one = started();
        Caches two = started();
        one.connect(shared);
        two.connect(shared);
        Cache<String> a = one.cache("names", "A#name", "", false, new TypeReference<String>() {});
        Cache<String> b = two.cache("names", "A#name", "", false, new TypeReference<String>() {});
        AtomicInteger loads = new AtomicInteger();
        a.get(new Object[] {1}, () -> "a" + loads.incrementAndGet());
        b.get(new Object[] {1}, () -> "b" + loads.incrementAndGet());
        assertEquals("b2", b.get(new Object[] {1}, () -> "b" + loads.incrementAndGet()));

        one.evict("names", 1);
        assertEquals("b3", b.get(new Object[] {1}, () -> "b" + loads.incrementAndGet()), "the other instance dropped its copy");
    }

    @Test
    void aValueLoadedWhileAnEvictionHappenedIsntStored() {
        Caches caches = started();
        Cache<String> names = caches.cache("names", "A#name", "", false, new TypeReference<String>() {});
        String loaded = names.get(new Object[] {1}, () -> {
            caches.evict("names", 1);        // a change commits while the old value is being read
            return "old";
        });
        assertEquals("old", loaded);
        assertEquals("new", names.get(new Object[] {1}, () -> "new"), "the old value wasn't put back");
    }

    @Test
    void longKeysAreHashed() {
        Caches caches = started();
        String key = caches.key(new Object[] {"x".repeat(300)});
        assertEquals(71, key.length());
        assertEquals("[1,\"a\"]", caches.key(new Object[] {1, "a"}));
    }
}
