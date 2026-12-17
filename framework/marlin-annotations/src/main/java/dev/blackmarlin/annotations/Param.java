package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Binds a path parameter such as {@code {id}}. Supported types: String, UUID, int, long, boolean, double and enums.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface Param {

    /** Path parameter name. Empty means the Java parameter name. */
    String value() default "";
}
