package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The tenant a row belongs to. Every generated query on the table filters by the current tenant
 * from {@link Tenants}, and inserts set it, so one tenant can't read or change another's rows.
 * A {@code @Query} on the repository must filter by {@code :tenant} itself.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD})
public @interface TenantId {
}
