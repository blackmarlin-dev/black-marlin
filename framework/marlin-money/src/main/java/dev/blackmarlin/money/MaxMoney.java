package dev.blackmarlin.money;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Requires a {@link Money} field in a request body to be at most an amount, in the field's own
 * currency: {@code @MaxMoney("5000000.00")}. {@code null} passes; a larger amount is a 400
 * naming the field.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER})
public @interface MaxMoney {

    /** The largest amount, such as {@code "5000000.00"}. */
    String value();

    /** Replaces the default message, which reads like "must be at most 5000000.00". */
    String message() default "";
}
