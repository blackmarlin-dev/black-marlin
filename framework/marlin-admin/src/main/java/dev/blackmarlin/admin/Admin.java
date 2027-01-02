package dev.blackmarlin.admin;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Puts an entity in the admin screen (ADR 0098). List the class in the admin module's
 * {@code controllers}; the processor checks every name against the entity's components and
 * writes {@code GET /admin/api/<table>} and {@code GET /admin/api/<table>/{id}}, behind the
 * class's access annotations, or its module's when it has none.
 *
 * <pre>{@code
 * @Admin(entity = Order.class, label = "Orders",
 *        list = {"number", "customer", "status", "total", "createdAt"},
 *        search = {"number", "customer"})
 * @Roles({"admin", "support"})
 * public class OrderAdmin {
 * }
 * }</pre>
 *
 * <p>A screen whose rows come from code, such as chat's reports, leaves {@code entity} out and
 * implements {@link AdminSection}; it's built like a controller, with what its constructor asks
 * for, and its name in the admin's paths comes from the class's name ({@code ChatReportsAdmin}
 * is {@code chat-reports}).
 *
 * <p>Nothing is in the admin until a class like this exists, so a new table never shows up there
 * by surprise. Staff see rows through the entity's repository: the current tenant's, without
 * soft-deleted rows. {@code @Encrypt} components show masked, and {@code @Mask} components as
 * their mask says.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Admin {

    /**
     * The {@code @Table} record the screen shows; left out by a class that implements
     * {@link AdminSection}.
     */
    Class<?> entity() default void.class;

    /** The screen's name for staff, such as "Orders"; the table's name in words by default. */
    String label() default "";

    /**
     * The components shown as the list's columns, in order; by default the first six that
     * aren't JSON, bytes or encrypted.
     */
    String[] list() default {};

    /**
     * String components the list's search box looks in, ignoring case; no search box without
     * them.
     */
    String[] search() default {};
}
