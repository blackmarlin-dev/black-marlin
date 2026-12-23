package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Tags a GET route with the data it reads, so the TypeScript client's cache refetches it when a
 * route that {@link Changes} the same tag succeeds (ADR 0043). Use it where the paths don't say
 * it: by default a change under {@code /orders} already refreshes the GET routes under
 * {@code /orders}.
 *
 * <pre>{@code
 * @Get("/stock/{sku}")
 * @Reads("stock")
 * public Stock stock(@Param String sku) { ... }
 * }</pre>
 *
 * <p>On a {@code @Controller}, it covers every GET route in it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Reads {

    /** The tags, such as {@code "orders"} or {@code "stock"}. */
    String[] value();
}
