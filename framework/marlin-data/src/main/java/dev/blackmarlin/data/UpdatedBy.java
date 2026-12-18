package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Who last changed the row: the subject of the current request's principal, set on insert,
 * {@code update} and {@code upsert}. Outside a request, or on a public route, the record's own
 * value is written. Must be a {@code String}, {@code UUID} or {@code Long}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD})
public @interface UpdatedBy {
}
