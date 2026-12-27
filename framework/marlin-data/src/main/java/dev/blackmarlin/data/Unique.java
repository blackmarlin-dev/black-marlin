package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * No two rows may hold the same values: a unique index the build checks against
 * {@code db/schema.json} and {@code marlin g migration} drafts. A duplicate then answers 409
 * naming the field, {@code fields: {email: "is already taken"}}, so a form can show it, with a
 * detail such as "Another user already has this email.", or {@link #message()}.
 *
 * <pre>{@code
 * @Table("users")
 * @Unique({"tenantId", "handle"})
 * public record User(@Id UUID id, @Unique String email, UUID tenantId, String handle) {}
 * }</pre>
 *
 * On a soft-delete entity, give it {@code where = "deleted_at is null"} so deleted rows don't keep
 * their values taken.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
@Repeatable(Unique.List.class)
public @interface Unique {

    /** The components that are unique together. Empty on a component. */
    String[] value() default {};

    /** A partial index: the rows it covers, in SQL, such as {@code "deleted_at is null"}. */
    String where() default "";

    /** Its name. Default: the table, the columns and {@code key}, such as {@code users_email_key}. */
    String name() default "";

    /**
     * The 409's detail when a value is taken, such as {@code "You've already saved this link."}.
     * Default: the entity and fields in words, such as "Another bookmark already has this owner
     * ID and URL."
     */
    String message() default "";

    /** Several unique rules on one record. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
    @interface List {
        Unique[] value();
    }
}
