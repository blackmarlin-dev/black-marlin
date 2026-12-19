package dev.blackmarlin.cache;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Evicts an entry of a {@link Cached} cache once the method returns, on every instance. Inside a
 * transaction the eviction waits for the commit, so readers can't cache the old value meanwhile.
 *
 * <pre>{@code
 * @Transactional
 * @CacheEvict(value = "products", key = "id")
 * public void rename(long id, String name) { ... }
 * }</pre>
 *
 * The {@link #key} parameters must match the cache's key in number and type; the build checks it.
 * Repeat the annotation to evict from several caches.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
@Repeatable(CacheEvict.List.class)
public @interface CacheEvict {

    /** The cache, as named by its {@link Cached} method. */
    String value();

    /** The parameters that make the key, by name, in the cache's key order. Empty for all of them. */
    String[] key() default {};

    /** Clear the whole cache instead of one entry. */
    boolean all() default false;

    /** Several evictions on one method. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    @interface List {
        CacheEvict[] value();
    }
}
