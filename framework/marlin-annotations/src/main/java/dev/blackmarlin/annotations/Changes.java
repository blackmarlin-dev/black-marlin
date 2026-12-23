package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Tags a POST, PUT, PATCH or DELETE route with the data it changes. When it succeeds, the
 * TypeScript client's cache refetches the GET routes that {@link Reads} those tags (ADR 0043).
 *
 * <pre>{@code
 * @Post("/checkout")
 * @Changes({"orders", "stock"})
 * public Receipt checkout(@Body Cart cart) { ... }
 * }</pre>
 *
 * <p>On a {@code @Controller}, it covers every route in it except its GET routes.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Changes {

    /** The tags, such as {@code "orders"} or {@code "stock"}. */
    String[] value();
}
