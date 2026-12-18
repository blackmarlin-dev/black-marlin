package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The column that links a component of a result shape to the shape's entity, when the foreign
 * keys in {@code db/schema.json} don't settle it: two keys between the same tables, a relation
 * without a key, or a build with no snapshot.
 *
 * <pre>{@code
 * record BookDetails(Book book, @Via("author_id") Author author, @Via("book_id") List<Chapter> chapters) {}
 * }</pre>
 *
 * For one related row, the column is on the entity ({@code books.author_id} references
 * {@code authors.id}) or on the related table ({@code covers.book_id} references
 * {@code books.id}); for a {@code List}, it is on the related table.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Via {

    /** The column, such as {@code author_id}. */
    String value();
}
