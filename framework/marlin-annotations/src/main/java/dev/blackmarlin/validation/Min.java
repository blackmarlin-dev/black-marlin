package dev.blackmarlin.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Requires a number of at least {@link #value()}. {@code null} passes.
 *
 * <p>Goes on a record component of a request body, or on a {@code @Query}, {@code @Param} or
 * {@code @Header} parameter. The processor generates the check at compile time; a failing request
 * gets a 400 problem response listing every invalid field.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER})
public @interface Min {
    /** Smallest allowed value. */
    long value();

    /** Replaces the default message, which reads like "must not be blank". */
    String message() default "";
}
