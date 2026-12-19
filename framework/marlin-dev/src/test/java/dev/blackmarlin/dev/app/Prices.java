package dev.blackmarlin.dev.app;

import dev.blackmarlin.cache.Cached;
import java.util.concurrent.atomic.AtomicInteger;

/** A cached price list. */
public class Prices {

    public final AtomicInteger loads = new AtomicInteger();

    @Cached(value = "prices", ttl = "PT10M")
    public long price(long id) {
        loads.incrementAndGet();
        return 1_000 + id * 25;
    }
}
