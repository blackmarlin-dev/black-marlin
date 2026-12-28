package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Records every change to this table in {@code marlin_audit_log}: who, when, the tenant, the
 * request id, the row and the action, written in the same statement as the change (ADR 0061).
 * On a {@code package-info.java}, it covers every {@code @Table} record in that package and the
 * packages under it; {@link NotAudited} leaves one out. Run {@code marlin add audit} for the table
 * and {@code AuditLog}, which reads it.
 *
 * <pre>{@code
 * @Audited(level = Audited.Level.ADVANCED)
 * @Table("payments")
 * public record Payment(@Id UUID id, Money amount, String status) {
 * }
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.PACKAGE})
public @interface Audited {

    /** How much each entry holds. */
    Level level() default Level.BASIC;

    /** How much an audit entry holds. */
    enum Level {
        /** Who, when, the tenant, the request id, the table, the row id and the action. */
        BASIC,
        /**
         * Basic, plus each column's value before and after the change. {@code @Encrypt} and
         * {@code @NotAudited} columns are recorded as "changed", never with their values.
         */
        ADVANCED
    }
}
