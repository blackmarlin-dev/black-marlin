package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The status codes of a successful response. One code sets the status: {@code @Status(201)}.
 * A route returning {@code Response<T>} lists every status it can answer, default first:
 * {@code @Status({200, 202})} (ADR 0075). Errors are thrown, not listed.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Status {

    /** The status codes, default first, for example {@code 201} or {@code {200, 202}}. */
    int[] value();
}
