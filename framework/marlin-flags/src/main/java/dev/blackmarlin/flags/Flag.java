package dev.blackmarlin.flags;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The route is there only while the flag is on for the caller; otherwise it answers 404, as if it
 * didn't exist (ADR 0060). On a controller it covers every route.
 *
 * <pre>{@code
 * @Post("/checkout/v2")
 * @Flag("new-checkout")
 * public Receipt checkout(@Body Cart cart) { ... }
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface Flag {

    /** The flag's name, such as {@code new-checkout}. */
    String value();
}
