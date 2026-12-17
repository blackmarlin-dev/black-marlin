package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a class whose {@code public static final String} constants are every role name the
 * app uses. Once a catalog exists, a role in {@code @Roles} that isn't in it fails
 * the build, with the closest name as a suggestion.
 *
 * <pre>{@code
 * @RoleCatalog
 * public final class AppRoles {
 *     public static final String ADMIN = "ADMIN";
 *     public static final String SUPPORT = "SUPPORT";
 * }
 * }</pre>
 *
 * <p>The catalog also goes into {@code marlin-metadata.json}, so tools can list roles that no
 * route uses yet. An app may have several catalogs; their names add up.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface RoleCatalog {
}
