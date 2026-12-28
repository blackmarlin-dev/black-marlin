package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * On a {@code @Table} record, leaves it out of a package's {@link Audited}. On a component of an
 * audited record, records the column as "changed", never with its values, as for
 * {@code @Encrypt} columns.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.RECORD_COMPONENT})
public @interface NotAudited {
}
