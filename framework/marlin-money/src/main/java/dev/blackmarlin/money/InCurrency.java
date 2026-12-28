package dev.blackmarlin.money;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Fixes the currency of a {@link Money} field in a request body. A client may then send the bare
 * amount, {@code "1250.00"}, as well as {@code {"amount": "1250.00", "currency": "NGN"}}; any
 * other currency is a 400 naming the field.
 *
 * <pre>{@code
 * public record Deposit(@InCurrency("NGN") @Positive Money amount) {}
 * }</pre>
 *
 * OpenAPI shows the one currency the field takes. Responses still write the whole object.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER, ElementType.METHOD})
public @interface InCurrency {

    /** The currency's code, such as {@code NGN}. */
    String value();
}
