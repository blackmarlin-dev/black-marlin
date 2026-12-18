package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Who added the row: the subject of the current request's principal, set on insert and never
 * changed by {@code update}. Outside a request, or on a public route, the record's own value is
 * kept. Must be a {@code String}, {@code UUID} or {@code Long}, matching the principal's subject.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD})
public @interface CreatedBy {
}
