package dev.blackmarlin.cache.app;

import dev.blackmarlin.cache.CacheEvict;
import dev.blackmarlin.cache.Cached;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/** Counts loads, so tests can tell a hit from a miss. */
public class Catalogue {

    public final AtomicInteger loads = new AtomicInteger();

    @Cached(value = "products", ttl = "PT10M")
    public Product product(long id) {
        loads.incrementAndGet();
        return new Product(id, "product " + id);
    }

    @Cached("slow")
    public Product slow(long id) throws InterruptedException {
        loads.incrementAndGet();
        Thread.sleep(150);
        return new Product(id, "slow " + id);
    }

    @Cached("maybe")
    public Optional<Product> maybe(long id) {
        loads.incrementAndGet();
        return id > 0 ? Optional.of(new Product(id, "maybe")) : Optional.empty();
    }

    @CacheEvict(value = "products", key = "id")
    public void rename(long id, String name) {
    }

    @CacheEvict(value = "products", all = true)
    public void reload() {
    }

    /** Calls from inside the class go through the cache too. */
    public List<Product> both() {
        return List.of(product(1), product(2));
    }
}
