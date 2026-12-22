package dev.blackmarlin.mongo;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.RequestScope;
import dev.blackmarlin.core.spi.DataScope;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * Tenant scope for MongoDB repositories. A provider is required only for documents with {@link TenantId}.
 * It's also the app's {@link DataScope}, so {@code @Cached} results and Kafka events are kept per tenant.
 */
public final class MongoTenants implements DataScope {
    private static final ScopedValue<String> AS = ScopedValue.newInstance();
    private static final ScopedValue<String> ACROSS = ScopedValue.newInstance();

    private final Function<Context, Optional<String>> resolver;
    private final String description;

    private MongoTenants(Function<Context, Optional<String>> resolver, String description) {
        this.resolver = resolver;
        this.description = description;
    }

    /** Resolve the tenant from a verified principal claim. */
    public static MongoTenants fromClaim(String claim) {
        if (claim == null || claim.isBlank()) throw new IllegalArgumentException("Name the principal claim that holds the tenant id.");
        return new MongoTenants(ctx -> Principal.current(ctx).map(Principal::claims).map(c -> c.get(claim))
            .map(String::valueOf).filter(v -> !v.isBlank()), "the signed-in caller's '" + claim + "' claim");
    }

    /** Resolve a tenant from the current request, for example from a verified subdomain mapping. */
    public static MongoTenants from(Function<Context, Optional<String>> resolver) {
        return new MongoTenants(java.util.Objects.requireNonNull(resolver), "the app's tenant resolver");
    }

    /** The current tenant, or null only inside {@link #acrossTenants}. */
    public String scope() {
        if (ACROSS.isBound()) return null;
        return current();
    }

    /** The tenant for the current request or an explicit {@link #runAs} scope. */
    public String current() {
        if (AS.isBound()) return AS.get();
        if (ACROSS.isBound()) {
            throw new IllegalStateException("A tenant-scoped write needs one tenant. Use runAs(tenant, ...) inside acrossTenants.");
        }
        Optional<Context> context = RequestScope.find();
        if (context.isEmpty()) {
            throw new IllegalStateException("No MongoDB tenant is set outside a request. Use mongoTenants.runAs(tenantId, () -> ...).");
        }
        return resolver.apply(context.get()).filter(value -> !value.isBlank()).orElseThrow(() -> new HttpStatusException(403,
            "This request has no tenant, so tenant-scoped MongoDB data can't be used. The tenant comes from " + description + "."));
    }

    /**
     * The tenant for caches and events: {@code tenant:<id>}, {@code across-tenants} inside
     * {@link #acrossTenants}, or null when no tenant is known. The same values as marlin-data's
     * {@code Tenants}, so an app with both keys its caches the same way.
     */
    @Override
    public String dataScope() {
        if (ACROSS.isBound()) return "across-tenants";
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
        return AS.isBound() || ACROSS.isBound()
            || RequestScope.find().flatMap(resolver).filter(value -> !value.isBlank()).isPresent();
    }

    /** Run a job or test for one tenant. */
    public <T> T runAs(String tenant, Callable<T> work) throws Exception {
        if (tenant == null || tenant.isBlank()) throw new IllegalArgumentException("runAs needs a tenant id.");
        return ScopedValue.where(AS, tenant).call(work::call);
    }

    /** Run an explicitly audited operation across all tenants, normally for operator reports. */
    public <T> T acrossTenants(String reason, Callable<T> work) throws Exception {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("Say why the work reads every tenant, for the audit log.");
        Audit.success("tenancy.across-tenants", null, Map.of("reason", reason));
        return ScopedValue.where(ACROSS, reason).call(work::call);
    }
}
