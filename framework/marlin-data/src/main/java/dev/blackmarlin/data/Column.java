package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The column a record component maps to, and what the column is like. Without it a component maps
 * to its name in snake_case.
 *
 * <p>Migrations own the table: nothing here creates or changes a column. The build checks each
 * attribute against {@code db/schema.json} (written by {@code marlin db sync}) and fails, naming
 * the fix, when the column disagrees; {@code marlin g migration} drafts the change instead.
 *
 * <pre>{@code
 * record Account(
 *     @Id Long id,
 *     @Column(length = 80, unique = true) String email,
 *     @Column(precision = 19, scale = 4) BigDecimal balance,
 *     @Column(insertable = false, updatable = false) Instant createdAt) {}
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD})
public @interface Column {

    /** The column name; the same as {@link #name()}. Set one of them, or neither. */
    String value() default "";

    /** The column name, when it isn't the component's name in snake_case. */
    String name() default "";

    /** The column allows null; without it the build expects NOT NULL. */
    boolean nullable() default false;

    /** A unique index on this one column, checked like {@link Unique @Unique}. */
    boolean unique() default false;

    /** The most characters a String holds: the column is character varying of at least this. */
    int length() default 0;

    /** The digits in all a BigDecimal holds; the column is numeric with room for them. */
    int precision() default 0;

    /** The digits after the point a BigDecimal holds; needs {@link #precision()}. */
    int scale() default 0;

    /** The column's type as SQL, such as {@code "numeric(19,4) default 0"}; the build checks the type part. */
    String columnDefinition() default "";

    /** Inserts write the column; false leaves it to a default or a trigger. */
    boolean insertable() default true;

    /** Updates write the column; false keeps the value it was inserted with. */
    boolean updatable() default true;

    /** The column's comment in the database; a different one is a warning. */
    String comment() default "";
}
