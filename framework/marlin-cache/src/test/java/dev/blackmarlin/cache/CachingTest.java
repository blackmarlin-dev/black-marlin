package dev.blackmarlin.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.cache.app.CacheTestModule;
import dev.blackmarlin.cache.app.Catalogue;
import dev.blackmarlin.cache.app.Product;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.TestApp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Cached methods in a running app: hits, evictions, transactions, tenants and stampedes. */
class CachingTest {

    private static <T> T asTenant(TestApp app, String tenant, Callable<T> work) throws Exception {
        return app.get(Tenants.class).runAs(tenant, work);
    }

    @Test
    void aResultIsLoadedOnceAndEvictedAfterAChange() throws Exception {
        try (TestApp app = TestApp.start(CacheTestModule.class)) {
            Catalogue catalogue = app.get(Catalogue.class);
            asTenant(app, "acme", () -> {
                Product first = catalogue.product(1);
                assertSame(first, catalogue.product(1), "the second call is a hit");
                assertEquals(1, catalogue.loads.get());
                catalogue.both();
                assertEquals(2, catalogue.loads.get(), "a call from inside the class went through the cache: only 2 loaded");

                catalogue.rename(1, "renamed");
                catalogue.product(1);
                catalogue.product(2);
                assertEquals(3, catalogue.loads.get(), "only product 1 was evicted");
                catalogue.reload();
                catalogue.product(2);
                assertEquals(4, catalogue.loads.get(), "all = true cleared the cache");
                return null;
            });
            Caches.Stats products = app.get(Caches.class).stats().stream().filter(s -> s.name().equals("products")).findFirst().orElseThrow();
            assertEquals("memory", products.store());
            assertEquals(4, products.misses());
            assertTrue(products.hits() >= 2, products.toString());
        }
    }

    @Test
    void eachTenantHasItsOwnEntries() throws Exception {
        try (TestApp app = TestApp.start(CacheTestModule.class)) {
            Catalogue catalogue = app.get(Catalogue.class);
            asTenant(app, "acme", () -> catalogue.product(1));
            asTenant(app, "globex", () -> catalogue.product(1));
            asTenant(app, "acme", () -> catalogue.product(1));
            assertEquals(2, catalogue.loads.get());
            app.get(Tenants.class).acrossTenants("report", () -> catalogue.product(1));
            assertEquals(3, catalogue.loads.get(), "work across tenants doesn't reuse a tenant's entry");
        }
    }

    @Test
    void insideATransactionTheCacheIsSkippedAndEvictionsWaitForTheCommit() throws Exception {
        try (TestApp app = TestApp.start(CacheTestModule.class)) {
            Catalogue catalogue = app.get(Catalogue.class);
            Db db = app.get(Db.class);
            Caches caches = app.get(Caches.class);
            catalogue.product(7);
            db.inTransaction(() -> {
                catalogue.product(8);
                catalogue.product(8);
                catalogue.rename(7, "renamed");
                assertEquals(0, stats(caches, "products").evictions(), "the eviction waits for the commit");
                return null;
            });
            assertEquals(3, catalogue.loads.get(), "inside the transaction both calls loaded");
            assertEquals(1, stats(caches, "products").evictions());
            catalogue.product(8);
            assertEquals(4, catalogue.loads.get(), "nothing loaded in the transaction was stored");

            catalogue.product(9);
            assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
                catalogue.rename(9, "renamed");
                throw new IllegalStateException("roll back");
            }));
            catalogue.product(9);
            assertEquals(5, catalogue.loads.get(), "a rolled-back change evicts nothing");
        }
    }

    @Test
    void oneCallerLoadsAMissingValueWhileOthersWait() throws Exception {
        try (TestApp app = TestApp.start(CacheTestModule.class); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Catalogue catalogue = app.get(Catalogue.class);
            List<Future<Product>> calls = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                calls.add(pool.submit(() -> catalogue.slow(3)));
            }
            for (Future<Product> call : calls) {
                assertEquals("slow 3", call.get().name());
            }
            assertEquals(1, catalogue.loads.get());
        }
    }

    @Test
    void emptyResultsArentCached() throws Exception {
        try (TestApp app = TestApp.start(CacheTestModule.class)) {
            Catalogue catalogue = app.get(Catalogue.class);
            assertEquals(Optional.empty(), catalogue.maybe(0));
            assertEquals(Optional.empty(), catalogue.maybe(0));
            assertEquals("maybe", catalogue.maybe(5).orElseThrow().name());
            assertEquals("maybe", catalogue.maybe(5).orElseThrow().name());
            assertEquals(3, catalogue.loads.get());
        }
    }

    @Test
    void settingsOverrideTheAnnotation() throws Exception {
        try (TestApp app = TestApp.builder(CacheTestModule.class).property("marlin.caches.products.ttl", "PT0.1S").start()) {
            Catalogue catalogue = app.get(Catalogue.class);
            catalogue.product(1);
            Thread.sleep(150);
            catalogue.product(1);
            assertEquals(2, catalogue.loads.get(), "the entry expired after the configured ttl");
        }
        try (TestApp app = TestApp.builder(CacheTestModule.class).property("marlin.cache.enabled", "false").start()) {
            Catalogue catalogue = app.get(Catalogue.class);
            catalogue.product(1);
            catalogue.product(1);
            assertEquals(2, catalogue.loads.get(), "caching is off");
        }
        IllegalStateException noRedis = assertThrows(IllegalStateException.class,
            () -> TestApp.builder(CacheTestModule.class).property("marlin.cache.store", "redis").start().close());
        assertTrue(rootMessage(noRedis).contains("Cache maybe is kept in redis, but no Redis is provided. Run `marlin add redis`"),
            rootMessage(noRedis));
    }

    @Test
    void unknownCachesAreNamedInTheError() throws Exception {
        try (TestApp app = TestApp.start(CacheTestModule.class)) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> app.get(Caches.class).evict("prodcuts", 1));
            assertEquals("There's no cache named prodcuts. Caches are named by @Cached(\"...\") on the method that fills them;"
                + " this app has maybe, products, slow.", e.getMessage());
        }
    }

    private static Caches.Stats stats(Caches caches, String name) {
        return caches.stats().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
    }

    private static String rootMessage(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            all.append(c.getMessage()).append(" | ");
        }
        return all.toString();
    }
}
