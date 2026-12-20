package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An index the table needs. The build checks it against {@code db/schema.json} and
 * {@code marlin g migration} drafts it, so the index a query relies on can't be forgotten.
 *
 * <pre>{@code
 * @Table("users")
 * @Index({"tenantId", "createdAt desc"})
 * @Index(value = "tags", using = Index.Using.GIN)
 * public record User(@Id UUID id, @Index UUID teamId, UUID tenantId, List<String> tags, Instant createdAt) {}
 * }</pre>
 *
 * On a component it covers that one column. On the record it names components, each with
 * {@code asc} or {@code desc} if the order matters, and repeats for several indexes. The table can
 * hold more indexes than the record declares.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
@Repeatable(Index.List.class)
public @interface Index {

    /** The components, in order, such as {@code "createdAt desc"}. Empty on a component. */
    String[] value() default {};

    /** Whether no two rows may hold the same values. {@link Unique} says the same more briefly. */
    boolean unique() default false;

    /** A partial index: the rows it covers, in SQL, such as {@code "deleted_at is null"}. */
    String where() default "";

    /** How Postgres builds it. */
    Using using() default Using.BTREE;

    /** Its name. Default: the table, the columns and {@code idx} ({@code key} when unique), such as {@code users_team_id_idx}. */
    String name() default "";

    /** Postgres's index methods. */
    enum Using {
        /** Equality, ranges and sorting: the default. */
        BTREE,
        /** Equality only, on one column. */
        HASH,
        /** Arrays, jsonb and full-text search. */
        GIN,
        /** Ranges, geometry and nearest-neighbour searches. */
        GIST,
        /** Very large tables whose rows arrive in order, such as by time. */
        BRIN
    }

    /** Several indexes on one record. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
    @interface List {
        Index[] value();
    }
}
