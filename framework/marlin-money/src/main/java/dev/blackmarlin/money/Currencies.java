package dev.blackmarlin.money;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Limits the currencies a {@link Money} field in a request body accepts:
 * {@code @Currencies({"NGN", "USD", "GHS"})}. Another currency is a 400 naming the field and the
 * ones it takes; {@code null} passes. OpenAPI lists them as the currency's values.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER})
public @interface Currencies {

    /** The currencies' codes, such as {@code {"NGN", "USD"}}. */
    String[] value();

    /** Replaces the default message, which reads like "must be NGN or USD". */
    String message() default "";
}
