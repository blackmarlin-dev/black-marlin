package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs interceptors around a route handler, after its guards. On a class it applies to every
 * route; on a method it adds to the class's interceptors, which run first.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface UseInterceptors {
    /** Interceptor classes. Each must implement {@code Interceptor} and be a provider available to the module. */
    Class<?>[] value();
}
