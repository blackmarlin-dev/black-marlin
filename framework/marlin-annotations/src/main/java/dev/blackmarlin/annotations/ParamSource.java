package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Turns an annotation into a route parameter source, like a NestJS custom parameter decorator.
 * The processor fills each parameter carrying that annotation by calling the resolver, and checks
 * at compile time that the resolver's type fits the parameter.
 *
 * <pre>{@code
 * @ParamSource(TenantResolver.class)
 * @Retention(RetentionPolicy.CLASS)
 * @Target(ElementType.PARAMETER)
 * public @interface CurrentTenant {}
 *
 * public final class TenantResolver implements ParamResolver<Tenant> {
 *     public Tenant resolve(Context ctx) { ... }
 * }
 *
 * @Get("/invoices")
 * public List<Invoice> list(@CurrentTenant Tenant tenant) { ... }
 * }</pre>
 *
 * <p>The resolver is taken from the module's providers if it's there, so it can have
 * dependencies; otherwise it needs a public no-argument constructor.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.ANNOTATION_TYPE)
public @interface ParamSource {

    /** A {@code dev.blackmarlin.core.http.ParamResolver} implementation. */
    Class<?> value();
}
