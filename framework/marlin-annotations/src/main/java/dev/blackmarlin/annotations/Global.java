package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Makes a {@link Module}'s exports injectable in every module of the app, without importing it
 * (ADR 0057). The root module imports it, once; other modules don't. Providers it doesn't export
 * stay private to it, and it's wired before the rest of the app.
 *
 * <pre>{@code
 * @Global
 * @Module(providers = AuditWriter.class, exports = AuditWriter.class)
 * public final class CommonModule {}
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Global {
}
