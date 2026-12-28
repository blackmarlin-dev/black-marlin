package dev.blackmarlin.data;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.access.TenantHosts;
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
    /** Set for tenants from the host, which the fluent methods below refine. */
    private final TenantHosts hosts;

    private Tenants(Function<Context, Optional<String>> resolver, String description) {
        this(resolver, description, null);
    }

    private Tenants(Function<Context, Optional<String>> resolver, String description, TenantHosts hosts) {
        this.resolver = resolver;
        this.description = description;
        this.hosts = hosts;
    }

    private static Tenants of(TenantHosts hosts) {
        return new Tenants(hosts::resolve, hosts.description(), hosts);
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
     * The tenant from the request's host: {@code acme} for {@code acme.shelf.app} (ADR 0077). The
     * base domain itself and reserved names ({@code www}, {@code api}, {@code app}, {@code admin},
     * {@code static}, {@code mail}) have no tenant. In the {@code dev} profile
     * {@code acme.localhost} works too. Add {@link #orClaim} so a signed-in caller's tenant must
     * match the host's.
     *
     * <pre>{@code
     * return Tenants.fromSubdomain("shelf.app").orClaim("tenant");
     * }</pre>
     *
     * @param bases base domains, beside any in {@code marlin.tenants.subdomain.base}
     * @return the tenants
     */
    public static Tenants fromSubdomain(String... bases) {
        return of(TenantHosts.fromSubdomain(bases));
    }

    /**
     * Uses the caller's claim when the host has no tenant (such as {@code api.shelf.app}), and
     * refuses with 403 a caller whose claim names another tenant than the host.
     *
     * @param claim the claim, such as {@code tenant}
     * @return the tenants
     */
    public Tenants orClaim(String claim) {
        return of(hosts("orClaim").orClaim(claim));
    }

    /**
     * Names under the base domain that are never tenants, in place of the defaults.
     *
     * @param names the reserved names
     * @return the tenants
     */
    public Tenants reserved(String... names) {
        return of(hosts("reserved").reserved(names));
    }

    /**
     * Whole hosts of tenants, such as {@code books.acme.com}, looked up by the function and kept
     * for {@code marlin.tenants.subdomain.cache} (60 seconds), misses included.
     *
     * @param lookup the tenant of a host, or empty
     * @return the tenants
     */
    public Tenants customDomains(Function<String, Optional<String>> lookup) {
        return of(hosts("customDomains").customDomains(lookup));
    }

    /**
     * Which subdomains are tenants; others answer 404 without saying whether the tenant exists.
     *
     * @param exists whether a tenant id exists
     * @return the tenants
     */
    public Tenants knownBy(java.util.function.Predicate<String> exists) {
        return of(hosts("knownBy").knownBy(exists));
    }

    /**
     * Lets callers with this role use any tenant's host, each request recorded as a
     * {@code tenancy.cross-tenant} audit event.
     *
     * @param role the role, such as {@code operator}
     * @return the tenants
     */
    public Tenants allowCrossTenant(String role) {
        return of(hosts("allowCrossTenant").allowCrossTenant(role));
    }

    private TenantHosts hosts(String method) {
        if (hosts == null) {
            throw new IllegalStateException(method + "(...) refines tenants from the host, so it goes after"
                + " Tenants.fromSubdomain(...), as in Tenants.fromSubdomain(\"shelf.app\")." + method + "(...).");
        }
        return hosts;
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
        return resolver.apply(ctx.get()).orElseThrow(() -> hosts != null ? hosts.noTenant() : new HttpStatusException(403,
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
