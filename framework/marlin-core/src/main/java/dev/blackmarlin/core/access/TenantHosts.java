package dev.blackmarlin.core.access;

import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.TrustedProxies;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The tenant of a request from its host, such as {@code acme} for {@code acme.shelf.app}, and
 * optionally from the signed-in caller's claim too (ADR 0077). marlin-data's {@code Tenants} and
 * marlin-mongo's {@code MongoTenants} build one with {@code fromSubdomain(...)}; apps don't use
 * it directly.
 *
 * <ul>
 *   <li>The host is {@code Host}, or {@code X-Forwarded-Host} from a proxy listed in
 *   {@code marlin.server.trusted-proxies}.</li>
 *   <li>The tenant is the one label under a base domain. The base domain itself, reserved names
 *   and deeper names have none. In the {@code dev} profile, {@code localhost} is a base domain
 *   too, so {@code acme.localhost:6275} works.</li>
 *   <li>Other hosts are custom domains, looked up with {@link #customDomains}.</li>
 *   <li>With {@link #orClaim}, a host's tenant and the caller's claim must agree: a caller of
 *   {@code acme} on {@code globex}'s host is refused with 403.</li>
 * </ul>
 */
public final class TenantHosts {

    /** Never tenants unless {@link #reserved} says otherwise. */
    public static final Set<String> RESERVED = Set.of("www", "api", "app", "admin", "static", "mail");
    /** Base domains in config, beside the ones in code. */
    public static final String BASES = "marlin.tenants.subdomain.base";
    /** How long custom-domain and known-tenant answers are kept, misses included. */
    public static final String CACHE = "marlin.tenants.subdomain.cache";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.tenancy");
    private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern HOST = Pattern.compile("[a-z0-9.-]{1,253}");
    /** Past this many cached hosts the cache starts over, so made-up hosts can't fill memory. */
    private static final int MAX_CACHED = 10_000;
    private static final String NOWHERE = "Nothing is served at this address. Check the address you used.";

    private final List<String> bases;
    private final Set<String> reserved;
    private final Function<String, Optional<String>> customDomains;
    private final Predicate<String> known;
    private final String claim;
    private final String crossTenantRole;
    /** The request attribute holding this resolver's host tenant, once worked out. */
    private final String attribute = "marlin.tenant-host." + Integer.toHexString(System.identityHashCode(this));
    private final Map<String, Cached> domains = new ConcurrentHashMap<>();
    private final Map<String, Cached> knownTenants = new ConcurrentHashMap<>();
    private volatile Settings settings;

    private TenantHosts(List<String> bases, Set<String> reserved, Function<String, Optional<String>> customDomains,
                        Predicate<String> known, String claim, String crossTenantRole) {
        this.bases = bases;
        this.reserved = reserved;
        this.customDomains = customDomains;
        this.known = known;
        this.claim = claim;
        this.crossTenantRole = crossTenantRole;
    }

    /**
     * Tenants from the label under these base domains, plus any in
     * {@code marlin.tenants.subdomain.base}.
     *
     * @param bases base domains such as {@code shelf.app}; may be empty when config lists them
     * @return the resolver
     */
    public static TenantHosts fromSubdomain(String... bases) {
        List<String> list = new ArrayList<>();
        for (String base : bases) {
            list.add(base(base, "fromSubdomain"));
        }
        return new TenantHosts(List.copyOf(list), RESERVED, null, null, null, null);
    }

    /**
     * Uses this claim of the signed-in caller when the host has no tenant, such as on
     * {@code api.shelf.app}, and refuses a caller whose claim names another tenant than the host.
     *
     * @param claim the claim, such as {@code tenant}
     * @return a copy with the claim
     */
    public TenantHosts orClaim(String claim) {
        if (claim == null || claim.isBlank()) {
            throw new IllegalArgumentException("orClaim needs the claim that holds the tenant, such as \"tenant\".");
        }
        return new TenantHosts(bases, reserved, customDomains, known, claim, crossTenantRole);
    }

    /**
     * Names under the base domains that are never tenants, replacing the defaults
     * ({@code www, api, app, admin, static, mail}).
     *
     * @param names the reserved names
     * @return a copy with them
     */
    public TenantHosts reserved(String... names) {
        Set<String> set = new java.util.HashSet<>();
        for (String name : names) {
            set.add(name.strip().toLowerCase(Locale.ROOT));
        }
        return new TenantHosts(bases, Set.copyOf(set), customDomains, known, claim, crossTenantRole);
    }

    /**
     * Whole hosts that belong to a tenant, such as {@code books.acme.com}: the lookup, usually a
     * table, returns the tenant or empty. Answers are kept for {@code marlin.tenants.subdomain.cache}
     * (60 seconds), misses included, so unknown hosts don't each reach the database.
     *
     * @param lookup the tenant of a host, lowercase and without the port
     * @return a copy with the lookup
     */
    public TenantHosts customDomains(Function<String, Optional<String>> lookup) {
        return new TenantHosts(bases, reserved, Objects.requireNonNull(lookup, "lookup"), known, claim, crossTenantRole);
    }

    /**
     * Which subdomains are tenants: a host for any other answers 404, without saying whether the
     * tenant exists. Answers are kept like {@link #customDomains}'. Without it, every label is a
     * tenant, which then simply has no rows.
     *
     * @param exists whether a tenant id exists
     * @return a copy with the check
     */
    public TenantHosts knownBy(Predicate<String> exists) {
        return new TenantHosts(bases, reserved, customDomains, Objects.requireNonNull(exists, "exists"), claim, crossTenantRole);
    }

    /**
     * Lets callers with this role, such as platform operators, use any tenant's host though their
     * claim names another. Each such request is recorded as a {@code tenancy.cross-tenant} audit
     * event.
     *
     * @param role the role
     * @return a copy allowing it
     */
    public TenantHosts allowCrossTenant(String role) {
        if (role == null || role.isBlank()) {
            throw new IllegalArgumentException("allowCrossTenant needs a role, such as \"operator\".");
        }
        return new TenantHosts(bases, reserved, customDomains, known, claim, role);
    }

    /** Where tenants come from, for error messages. */
    public String description() {
        String hosts = "the request's host (" + (bases.isEmpty() ? BASES : String.join(", ", bases)) + ")";
        return claim == null ? hosts : hosts + ", or the signed-in caller's '" + claim + "' claim";
    }

    /**
     * The request's tenant: the host's, else the claim's.
     *
     * @param ctx the request
     * @return the tenant, or empty when neither names one
     * @throws HttpStatusException 404 for a host of an unknown tenant, 403 when the host and the
     *                             caller's claim name different tenants
     */
    public Optional<String> resolve(Context ctx) {
        Optional<String> host = hostTenant(ctx);
        Optional<String> claimed = claim == null ? Optional.empty() : Principal.current(ctx).map(Principal::claims)
            .map(c -> c.get(claim)).map(String::valueOf).filter(v -> !v.isBlank());
        if (host.isEmpty()) {
            return claimed;
        }
        if (claimed.isPresent() && !claimed.get().equals(host.get())) {
            Principal principal = Principal.current(ctx).orElseThrow();
            if (crossTenantRole != null && principal.hasRole(crossTenantRole)) {
                if (ctx.attribute(attribute + ".cross") == null) {
                    ctx.attribute(attribute + ".cross", Boolean.TRUE);
                    Audit.success("tenancy.cross-tenant", host.get(), Map.of("home", claimed.get(), "role", crossTenantRole));
                }
                return host;
            }
            LOG.log(System.Logger.Level.WARNING, principal.subject() + " of tenant " + claimed.get() + " (claim '" + claim
                + "') used the host of tenant " + host.get() + "; refused with 403. If this caller should reach every tenant,"
                + " give them a role and use allowCrossTenant(role).");
            Audit.denied("tenancy.mismatch", host.get(), Map.of("claimed", claimed.get()));
            throw new HttpStatusException(403, "This account belongs to another organisation than this address. Sign in at"
                + " your own organisation's address.");
        }
        return host;
    }

    /** The error for a request that needs a tenant and has none: 404, as for an address with nothing there. */
    public HttpStatusException noTenant() {
        return new HttpStatusException(404, NOWHERE);
    }

    private Optional<String> hostTenant(Context ctx) {
        Optional<String> done = ctx.attribute(attribute);
        if (done != null) {
            return done;
        }
        Optional<String> tenant = fromHost(ctx);
        ctx.attribute(attribute, tenant);
        return tenant;
    }

    private Optional<String> fromHost(Context ctx) {
        Settings s = settings(ctx.config());
        String host = host(ctx, s.proxies);
        if (host == null) {
            return Optional.empty();
        }
        for (String base : s.bases) {
            if (host.equals(base)) {
                return Optional.empty();
            }
            if (host.endsWith("." + base)) {
                String label = host.substring(0, host.length() - base.length() - 1);
                if (label.indexOf('.') >= 0 || !LABEL.matcher(label).matches()) {
                    throw noTenant();        // a.b.shelf.app, or a name no tenant can have
                }
                if (reserved.contains(label)) {
                    return Optional.empty();
                }
                if (known != null && !cached(knownTenants, label, s.cache, id -> known.test(id) ? Optional.of(id)
                    : Optional.empty()).isPresent()) {
                    throw noTenant();
                }
                return Optional.of(label);
            }
        }
        if (customDomains == null) {
            return Optional.empty();
        }
        return cached(domains, host, s.cache, customDomains);
    }

    /** The host, lowercase, without the port or a trailing dot; null for an IP address or a malformed one. */
    private static String host(Context ctx, TrustedProxies proxies) {
        String raw = null;
        if (proxies.trusts(ctx.remoteAddress())) {
            raw = ctx.header("X-Forwarded-Host").map(v -> v.split(",", 2)[0].strip()).filter(v -> !v.isEmpty()).orElse(null);
        }
        if (raw == null) {
            raw = ctx.header("Host").orElse(null);
        }
        if (raw == null || raw.startsWith("[")) {
            return null;
        }
        String host = raw.toLowerCase(Locale.ROOT);
        int colon = host.indexOf(':');
        if (colon >= 0) {
            host = host.substring(0, colon);
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (!HOST.matcher(host).matches() || host.chars().allMatch(c -> c == '.' || Character.isDigit(c))) {
            return null;
        }
        return host;
    }

    private static Optional<String> cached(Map<String, Cached> cache, String key, Duration ttl,
                                           Function<String, Optional<String>> lookup) {
        long now = System.nanoTime();
        Cached hit = cache.get(key);
        if (hit != null && now - hit.at < ttl.toNanos()) {
            return hit.tenant;
        }
        Optional<String> tenant = Objects.requireNonNull(lookup.apply(key), "the lookup returned null; return Optional.empty()")
            .map(String::strip).filter(v -> !v.isEmpty());
        if (cache.size() >= MAX_CACHED) {
            cache.clear();
        }
        cache.put(key, new Cached(tenant, now));
        return tenant;
    }

    private record Cached(Optional<String> tenant, long at) {
    }

    /** What config adds, read once per config. */
    private record Settings(Config config, List<String> bases, TrustedProxies proxies, Duration cache) {
    }

    private Settings settings(Config config) {
        Settings s = settings;
        if (s != null && s.config == config) {
            return s;
        }
        List<String> all = new ArrayList<>(bases);
        for (String base : config.getList(BASES)) {
            all.add(base(base, BASES));
        }
        if (config.hasProfile("dev") && !all.contains("localhost")) {
            all.add("localhost");
        }
        if (all.isEmpty()) {
            throw new IllegalStateException("Tenants come from subdomains, but no base domain is set. Name it in"
                + " fromSubdomain(\"shelf.app\") or in " + BASES + ".");
        }
        // Longest first, so app.shelf.app as a base wins over shelf.app.
        all.sort(Comparator.comparingInt(String::length).reversed());
        s = new Settings(config, List.copyOf(all), TrustedProxies.fromConfig(config), config.getDuration(CACHE,
            Duration.ofSeconds(60)));
        settings = s;
        return s;
    }

    private static String base(String base, String where) {
        String b = base == null ? "" : base.strip().toLowerCase(Locale.ROOT);
        if (b.startsWith(".")) {
            b = b.substring(1);
        }
        if (b.isEmpty() || !HOST.matcher(b).matches() || b.contains("..") || b.contains("*")) {
            throw new IllegalArgumentException(where + " has '" + base + "', which isn't a domain. Write the base domain"
                + " alone, such as shelf.app, without a scheme, port or *.");
        }
        return b;
    }
}
