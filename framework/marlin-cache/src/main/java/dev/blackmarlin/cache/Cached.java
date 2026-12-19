package dev.blackmarlin.cache;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Caches the method's result by its parameters. The class's generated subclass looks the key up
 * and calls the method only on a miss, so calls from the same class are cached too.
 *
 * <pre>{@code
 * @Cached(value = "products", ttl = "PT10M")
 * public Product product(long id) { ... }
 * }</pre>
 *
 * <ul>
 *   <li>The key is the parameters, or those {@link #key} names. They must be values with a stable
 *       form: primitives, String, UUID, enums, java.time values, BigDecimal, records and
 *       collections of them. The build checks it.
 *   <li>With {@code Tenants} provided, entries are kept per tenant.
 *   <li>Inside an open transaction the cache is skipped, so uncommitted data is never cached.
 *   <li>{@code null} and empty {@code Optional} results aren't cached.
 *   <li>Settings under {@code marlin.caches.<name>} ({@code ttl}, {@code store},
 *       {@code max-entries}) override the annotation.
 * </ul>
 *
 * Evict entries with {@link CacheEvict} on the methods that change the data.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Cached {

    /** The cache's name, such as {@code products}: one {@code @Cached} method per name. */
    String value();

    /** How long an entry lives, as an ISO-8601 duration such as {@code PT10M}. Empty for {@code marlin.cache.ttl}. */
    String ttl() default "";

    /** The parameters that make the key, by name. Empty for all of them. */
    String[] key() default {};

    /**
     * Keep this cache in this process's memory even when {@code marlin.cache.store} is redis.
     * Results with {@code @Encrypt} components need it, so decrypted values never leave the process.
     */
    boolean local() default false;
}
