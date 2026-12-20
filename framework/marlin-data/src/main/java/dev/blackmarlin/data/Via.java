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
 *
 * <p>For many-to-many, name the join table instead. Its two foreign keys are found in the
 * snapshot, or named with {@code from} and {@code to}. It's read-only: add and remove links with
 * an entity for the join table, or a {@code @Query}.
 *
 * <pre>{@code
 * record OrderView(Order order, @Via(table = "order_tags") List<Tag> tags) {}
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Via {

    /** The column, such as {@code author_id}. */
    String value() default "";

    /** A join table linking the two, such as {@code order_tags}, for many-to-many. */
    String table() default "";

    /** The join table's column holding the entity's id, such as {@code order_id}. */
    String from() default "";

    /** The join table's column holding the related row's id, such as {@code tag_id}. */
    String to() default "";
}
