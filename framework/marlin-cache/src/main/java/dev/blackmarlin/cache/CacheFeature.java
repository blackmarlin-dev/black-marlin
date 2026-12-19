package dev.blackmarlin.cache;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.tx.Transactions;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Starts the app's {@link Caches} with its settings, the transactions and tenants it provides,
 * and Redis when a cache is kept there.
 */
public final class CacheFeature implements Feature {

    @Override
    public String name() {
        return "cache";
    }

    @Override
    public void install(MarlinApp app) {
        Optional<Caches> caches = app.container().find(Caches.class);
        if (caches.isEmpty()) {
            return;
        }
        List<Transactions> transactions = provided(app, Transactions.class);
        List<DataScope> scopes = provided(app, DataScope.class);
        if (scopes.size() > 1) {
            throw new IllegalStateException("Caches can key entries by one DataScope, but " + scopes.stream()
                .map(s -> s.getClass().getSimpleName()).toList() + " are provided. Keep one Tenants provider.");
        }
        Supplier<CacheStore> shared = () -> redisStore(app);
        caches.get().start(app.config(), shared, transactions, scopes.isEmpty() ? null : scopes.getFirst());
        if (app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            devRoutes(app, caches.get());
        }
    }

    /** The Dev UI's Caches section: each cache's settings and counts, and a way to empty it. */
    private static void devRoutes(MarlinApp app, Caches caches) {
        app.internalRoute(HttpMethod.GET, "/_marlin/api/caches", ctx -> ctx.json(caches.stats().stream()
            .map(s -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", s.name());
                row.put("source", s.source());
                row.put("store", s.store());
                row.put("ttlSeconds", s.ttl() == null ? null : s.ttl().toSeconds());
                row.put("hits", s.hits());
                row.put("misses", s.misses());
                row.put("bypasses", s.bypasses());
                row.put("evictions", s.evictions());
                return row;
            }).toList()), "marlin-cache#caches");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/caches/clear", ctx -> {
            if (ctx.header("X-Marlin-Dev").isEmpty()) {
                throw new HttpStatusException(403, "Send the X-Marlin-Dev header to clear a cache; the Dev UI does.");
            }
            String name = ctx.query("name").orElseThrow(() -> HttpStatusException.badRequest("Name the cache: ?name=..."));
            try {
                caches.clear(name);
            } catch (IllegalArgumentException e) {
                throw new HttpStatusException(404, e.getMessage());
            }
            ctx.noContent();
        }, "marlin-cache#caches-clear");
    }

    /** marlin-redis's Redis as a store, or null when none is provided; loaded only when a cache asks for redis. */
    private static CacheStore redisStore(MarlinApp app) {
        try {
            Class.forName("dev.blackmarlin.redis.Redis");
        } catch (ClassNotFoundException e) {
            return null;
        }
        return RedisStores.find(app);
    }

    private static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }

    /** Kept apart, so apps without marlin-redis never load its classes. */
    private static final class RedisStores {
        static CacheStore find(MarlinApp app) {
            List<dev.blackmarlin.redis.Redis> found = provided(app, dev.blackmarlin.redis.Redis.class);
            return found.isEmpty() ? null : new RedisCacheStore(found.getFirst());
        }
    }
}
