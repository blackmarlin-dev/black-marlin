package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * How a {@link Mapper} method fills one component of the record it returns, when the names
 * don't match. Give one of {@code from}, {@code constant} and {@code ignore}; {@code using} can
 * go with {@code from}, or alone for the source's component of the same name.
 *
 * <pre>{@code
 * @Mapping(target = "customerName", from = "customer.name")
 * @Mapping(target = "status", constant = "OPEN")
 * @Mapping(target = "phone", using = "formatPhone")
 * Order toEntity(NewOrder request, UUID id);
 *
 * default String formatPhone(String phone) { ... }
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
@Repeatable(Mapping.List.class)
public @interface Mapping {

    /** The component of the returned record. */
    String target();

    /** A parameter, or a path through record components such as {@code customer.name}. */
    String from() default "";

    /** A value for the component: text, a number, true or false, or an enum constant's name. */
    String constant() default "";

    /** A method of the mapper that converts the value, such as a default method. */
    String using() default "";

    /**
     * Leaves the component out: null, 0 or false in a new record, and the existing value in an
     * update, so a patch can never change it.
     */
    boolean ignore() default false;

    /** Several {@link Mapping}s on one method. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    @interface List {
        Mapping[] value();
    }
}
