package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Binds a request header, such as {@code @Header("X-Request-Id") String requestId}. Header names
 * are case-insensitive. A missing header is passed as {@code null}, or fails with 400 for a
 * primitive parameter.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface Header {

    /** Header name. Empty means the Java parameter name. */
    String value() default "";
}
