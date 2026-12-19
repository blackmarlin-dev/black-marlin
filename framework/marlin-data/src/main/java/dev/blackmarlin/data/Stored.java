package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The value stored for an enum constant, instead of its name. Put it on every constant of the
 * enum:
 *
 * <pre>{@code
 * public enum OrderStatus {
 *     @Stored("P") PENDING,
 *     @Stored("S") SHIPPED,
 *     @Stored("D") DELIVERED
 * }
 * }</pre>
 *
 * Every table, query parameter and {@code select()} condition then stores and compares {@code P},
 * {@code S} and {@code D}. Values that are all whole numbers ({@code @Stored("1")}) are stored as
 * numbers. The build writes {@code <Enum>_Stored}, with {@code code(value)} for hand-written
 * {@link Db} queries, which bind enums by name, and checks that each constant has a value of its
 * own.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.FIELD)
public @interface Stored {

    /** What the column holds for this constant, such as {@code "P"} or {@code "1"}. */
    String value();
}
