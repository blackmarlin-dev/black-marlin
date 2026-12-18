package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * SQL for a repository method, checked when the app is built. Name parameters with {@code :name},
 * matching the method's parameter names.
 *
 * <ul>
 *   <li>A full statement, starting with {@code select}, {@code with}, {@code insert},
 *       {@code update} or {@code delete}, runs as written. Result columns map to the returned
 *       record's components by name, in snake_case.</li>
 *   <li>Anything else is a condition on the repository's table, Panache-style:
 *       {@code @Query("status = :status order by created_at desc")} selects the entity's
 *       columns where it holds, and adds the tenant filter on tenant-scoped tables.</li>
 * </ul>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Query {

    /** The SQL, or a condition and order on the repository's table. */
    String value();

    /**
     * For a full statement on a tenant-scoped repository: whether it reads or changes every
     * tenant on purpose, without {@code :tenant}. Calls still need {@link Tenants#acrossTenants}.
     */
    boolean acrossTenants() default false;
}
