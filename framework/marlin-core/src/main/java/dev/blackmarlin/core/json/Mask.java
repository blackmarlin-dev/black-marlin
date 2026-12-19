package dev.blackmarlin.core.json;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * Masks a value in what the app sends out as JSON: responses, and results handed to AI models and
 * MCP clients. Storage, queued jobs and sessions keep the real value.
 *
 * <pre>{@code
 * public record CustomerView(UUID id, String name,
 *                            @Mask(keepLast = 4) String taxId,
 *                            @Mask(style = Mask.Style.EMAIL, unless = "customers.read-pii") String email) {}
 * }</pre>
 *
 * Masks have a fixed number of {@code *}, so they don't show how long the value is. {@code null}
 * stays {@code null}. A record's {@code toString()} still prints the value: use
 * {@link dev.blackmarlin.core.config.Secret} for a value that must never print.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
@JacksonAnnotationsInside
@JsonSerialize(using = MaskSerializer.class)
public @interface Mask {

    /** How much of a value stays visible. */
    enum Style {
        /** {@code ******}, or the characters {@code keepFirst} and {@code keepLast} name. */
        FULL,
        /** The first character of the name and the domain: {@code j******@example.com}. */
        EMAIL,
        /** A leading {@code +} with the next two digits, and the last two: {@code +44******89}. */
        PHONE
    }

    /**
     * How much stays visible.
     *
     * @return the style
     */
    Style style() default Style.FULL;

    /**
     * Characters shown at the start, with {@link Style#FULL}.
     *
     * @return the count
     */
    int keepFirst() default 0;

    /**
     * Characters shown at the end, with {@link Style#FULL}, such as 4 for a card's last digits.
     *
     * @return the count
     */
    int keepLast() default 0;

    /**
     * A permission that shows the whole value: a caller whose {@code Principal} holds it gets it
     * unmasked. Outside a request it stays masked.
     *
     * @return the permission, or empty
     */
    String unless() default "";
}
