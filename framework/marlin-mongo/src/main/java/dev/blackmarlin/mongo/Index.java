package dev.blackmarlin.mongo;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** An index on one component, or on the named components of a document record. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
@Repeatable(Index.List.class)
public @interface Index {
    /** Component names in index order, optionally followed by asc or desc. */
    String[] value() default {};
    boolean unique() default false;
    /** A MongoDB partial filter in JSON. */
    String where() default "";
    /** Time to live, such as 30d, 12h or PT30M. Only single-field indexes support it. */
    String expireAfter() default "";
    String name() default "";

    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
    @interface List {
        Index[] value();
    }
}
