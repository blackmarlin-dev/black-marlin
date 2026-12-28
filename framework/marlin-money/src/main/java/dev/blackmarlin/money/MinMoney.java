package dev.blackmarlin.money;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Requires a {@link Money} field in a request body to be at least an amount, in the field's own
 * currency: {@code @MinMoney("0.01")}. {@code null} passes; a smaller amount is a 400 naming the
 * field.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER})
public @interface MinMoney {

    /** The smallest amount, such as {@code "0.01"}. */
    String value();

    /** Replaces the default message, which reads like "must be at least 0.01". */
    String message() default "";
}
