package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Maps a record to a table. Each component is a column, named in snake_case unless it has
 * {@link Column}; one component is the {@link Id}.
 *
 * <pre>{@code
 * @Table("orders")
 * public record Order(@Id UUID id, UUID customerId, OrderStatus status, @Version int version) {}
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Table {

    /** The table name, such as {@code orders} or {@code sales.orders}. */
    String value();
}
