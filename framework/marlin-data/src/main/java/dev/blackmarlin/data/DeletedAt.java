package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Soft delete: when the row was deleted, or null while it's live. With this component,
 * {@code deleteById}, derived deletes and {@code select().delete()} set it to the database's
 * {@code now()} instead of removing the row, and every generated read skips rows where it's set.
 * A full-SQL {@code @Query} that reads the table must mention the column itself. Extend
 * {@link SoftDeleteRepository} to restore or purge rows. Must be an {@code Instant} or
 * {@code OffsetDateTime} on a nullable column.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD})
public @interface DeletedAt {
}
