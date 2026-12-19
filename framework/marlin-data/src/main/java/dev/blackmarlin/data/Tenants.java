package dev.blackmarlin.data;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.RequestScope;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * Which tenant the current work is for. Repositories of {@link TenantId} entities filter every
 * query by it and set it on inserts. Provide one from a module:
 *
 * <pre>{@code
 * @Provides
 * static Tenants tenants() {
 *     return Tenants.fromClaim("tenant");   // the signed-in caller's token claim
 * }
 * }</pre>
 *
 * <p>In a request the tenant comes from the resolver; a signed-in caller without one gets 403.
 * Outside requests, such as in jobs, name it with {@link #runAs}. Reading or changing every
 * tenant's rows takes {@link #acrossTenants}, which is audited.
 */
public final class Tenants implements dev.blackmarlin.core.spi.DataScope {

    private static final ScopedValue<String> AS = ScopedValue.newInstance();
    /** Bound while work runs across tenants; holds the reason. */
    private static final ScopedValue<String> ACROSS = ScopedValue.newInstance();

    private final Function<Context, Optional<String>> resolver;
    private final String description;

    private Tenants(Function<Context, Optional<String>> resolver, String description) {
        this.resolver = resolver;
        this.description = description;
    }

    /**
     * The tenant from a claim of the signed-in caller, such as a JWT's {@code tenant} claim.
     * Claims come from a verified credential, so callers can't pick another tenant.
     *
     * @param claim the claim name
     * @return the tenants
     */
    public static Tenants fromClaim(String claim) {
        return new Tenants(ctx -> Principal.current(ctx).map(Principal::claims).map(c -> c.get(claim))
            .map(String::valueOf).filter(v -> !v.isBlank()), "the signed-in caller's '" + claim + "' claim");
    }

    /**
     * The tenant from your own resolver, such as the request's subdomain. Don't trust a header
     * the client sets unless something checks it belongs to the caller.
     *
     * @param resolver the tenant of a request, or empty
     * @return the tenants
     */
    public static Tenants from(Function<Context, Optional<String>> resolver) {
        return new Tenants(resolver, "the app's tenant resolver");
    }

    /**
     * The tenant generated queries filter by, or {@code null} inside {@link #acrossTenants}.
     *
     * @return the tenant id as text
     */
    public String scope() {
        if (ACROSS.isBound()) {
            return null;
        }
        return current();
    }

    /** The current tenant; fails when there is none. */
    public String current() {
        if (AS.isBound()) {
            return AS.get();
        }
        Optional<Context> ctx = RequestScope.find();
        if (ctx.isEmpty()) {
            throw new DataException("No tenant: tenant-scoped data was used outside a request. Name the tenant with"
                + " tenants.runAs(tenantId, () -> ...), or use tenants.acrossTenants(reason, () -> ...) to work on every tenant.",
                null);
        }
        return resolver.apply(ctx.get()).orElseThrow(() -> new HttpStatusException(403,
            "This request has no tenant, so tenant-scoped data can't be used. The tenant comes from " + description + "."));
    }

    /**
     * The tenant for caches: {@code tenant:<id>}, {@code across-tenants} inside
     * {@link #acrossTenants}, or null when no tenant is known.
     */
    @Override
    public String dataScope() {
        if (ACROSS.isBound()) {
            return "across-tenants";
        }
        return known() ? "tenant:" + current() : null;
    }

    /** Runs work for the tenant in a {@code tenant:<id>} scope; other scopes run it as it is. */
    @Override
    public <T> T runIn(String scope, Callable<T> work) throws Exception {
        if (scope != null && scope.startsWith("tenant:") && scope.length() > "tenant:".length()) {
            return runAs(scope.substring("tenant:".length()), work);
        }
        return work.call();
    }

    /** Whether a tenant is known now, without failing. */
    public boolean known() {
        return AS.isBound() || ACROSS.isBound() || RequestScope.find().flatMap(resolver).isPresent();
    }

    /**
     * Runs work for one tenant, such as a job or a test.
     *
     * @param tenant the tenant id
     * @param work   the work
     * @return what the work returns
     */
    public <T> T runAs(String tenant, Callable<T> work) throws Exception {
        if (tenant == null || tenant.isBlank()) {
            throw new IllegalArgumentException("runAs needs a tenant id.");
        }
        return ScopedValue.where(AS, tenant).call(work::call);
    }

    /**
     * Runs work on every tenant's rows, such as a report for the operators. Recorded as a
     * {@code tenancy.across-tenants} audit event with the reason.
     *
     * @param reason why, for the audit log, such as "monthly billing run"
     * @param work   the work
     * @return what the work returns
     */
    public <T> T acrossTenants(String reason, Callable<T> work) throws Exception {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Say why the work reads every tenant, for the audit log.");
        }
        Audit.success("tenancy.across-tenants", null, Map.of("reason", reason));
        return ScopedValue.where(ACROSS, reason).call(work::call);
    }
}
