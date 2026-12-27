package dev.blackmarlin.mongo;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A unique index on one component or on the named components of a document. A duplicate answers
 * 409 with a detail such as "Another user already has this email.", or {@link #message()}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
@Repeatable(Unique.List.class)
public @interface Unique {
    String[] value() default {};
    String where() default "";
    String name() default "";

    /** The 409's detail when a value is taken. Default: the entity and fields in words. */
    String message() default "";

    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
    @interface List {
        Unique[] value();
    }
}
