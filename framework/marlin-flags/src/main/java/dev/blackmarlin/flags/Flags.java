package dev.blackmarlin.flags;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.RequestScope;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The app's feature flags (ADR 0060). Ask whether one is on for the current caller:
 *
 * <pre>{@code
 * if (flags.on("new-checkout")) { ... }
 * }</pre>
 *
 * <p>A flag is decided once per request: asking again in the same request gives the same answer,
 * even if the flag changes meanwhile. Flags under {@code marlin.flags} in configuration are fixed
 * for the deployment:
 * <pre>
 * marlin.flags:
 *   new-checkout: true          # on for everyone
 *   beta-search:
 *     roles: [beta]             # on for callers with the beta role,
 *     percentage: 10            # and for 10% of accounts
 *   pricing-v2:
 *     tenants: [acme]
 *     enabled: false            # off for everyone, whatever else it says
 * </pre>
 * Flags in the {@code marlin_flags} table change at runtime, with {@link #set}; the Dev UI toggles
 * them in dev, and every change is audited. A flag nobody set is off.
 */
public final class Flags {

    /** The request attribute holding the flags decided in this request. */
    static final String DECIDED = "marlin.flags.decided";

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,199}");
    private static final Set<String> SETTINGS = Set.of("enabled", "everyone", "accounts", "roles", "tenants", "percentage", "client",
        "description");

    private final FlagStore store;
    private final Map<String, FlagRule> configured;
    private final Supplier<String> tenant;
    private final Clock clock;
    private final Duration refreshEvery;
    private volatile Identify identify = Principal::current;
    private volatile Map<String, FlagRule> stored = Map.of();
    private volatile Instant loaded = Instant.MIN;

    private Flags(Builder b) {
        this.store = b.store;
        this.configured = Map.copyOf(b.configured);
        this.tenant = b.tenant;
        this.clock = b.clock;
        this.refreshEvery = b.refreshEvery;
    }

    /**
     * Flags from configuration, and from {@code store} for those that change at runtime:
     * <pre>{@code
     * Flags.builder(new DatabaseFlagStore(db)).fromConfig(config).build();
     * }</pre>
     */
    public static Builder builder(FlagStore store) {
        return new Builder(store);
    }

    // ---------------------------------------------------------------- deciding

    /** Whether {@code name} is on for the current caller; decided once per request. */
    public boolean on(String name) {
        Optional<Context> ctx = RequestScope.find();
        if (ctx.isEmpty()) {
            return on(name, Caller.anonymous());
        }
        Map<String, Boolean> decided = decided(ctx.get());
        Boolean known = decided.get(name);
        if (known != null) {
            return known;
        }
        boolean value = on(name, caller(ctx.get()));
        decided.put(name, value);
        return value;
    }

    /** Whether {@code name} is on for {@code caller}, such as in a job that acts for an account. */
    public boolean on(String name, Caller caller) {
        FlagRule rule = rule(name);
        return rule != null && rule.on(caller);
    }

    /** The flags clients may see, decided for the current caller: names and on or off, never the rules. */
    public Map<String, Boolean> evaluated() {
        Map<String, Boolean> out = new TreeMap<>();
        for (FlagRule rule : rules()) {
            if (rule.client()) {
                out.put(rule.name(), on(rule.name()));
            }
        }
        return out;
    }

    /** Every flag: configuration's, then the database's, by name. */
    public List<FlagRule> rules() {
        Map<String, FlagRule> all = new TreeMap<>(stored());
        all.putAll(configured);
        return List.copyOf(all.values());
    }

    /** One flag's rule, or empty when nobody set it. */
    public Optional<FlagRule> rule(String name, boolean refresh) {
        if (refresh) {
            loaded = Instant.MIN;
        }
        return Optional.ofNullable(rule(name));
    }

    private FlagRule rule(String name) {
        FlagRule fixed = configured.get(name);
        return fixed != null ? fixed : stored().get(name);
    }

    private Map<String, FlagRule> stored() {
        Instant now = clock.instant();
        if (loaded.isBefore(now.minus(refreshEvery))) {
            Map<String, FlagRule> fresh = new HashMap<>();
            for (FlagRule rule : store.all()) {
                fresh.put(rule.name(), rule);
            }
            stored = Map.copyOf(fresh);
            loaded = now;
        }
        return stored;
    }

    /** Who's calling, on public routes too: marlin-flags' feature connects the app's authenticators. */
    @FunctionalInterface
    interface Identify {
        Optional<Principal> caller(Context ctx) throws Exception;
    }

    void connect(Identify identify) {
        this.identify = identify;
    }

    private Caller caller(Context ctx) {
        Optional<Principal> principal;
        try {
            principal = identify.caller(ctx);
        } catch (Exception e) {
            // Credentials that don't check out, on a route that doesn't need them: decided as for no one.
            principal = Optional.empty();
        }
        if (principal.isEmpty()) {
            return Caller.anonymous();
        }
        String t = null;
        try {
            t = tenant.get();
        } catch (RuntimeException e) {
            // A caller without a tenant: the tenant rules don't apply.
        }
        return Caller.of(principal.get(), t);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Boolean> decided(Context ctx) {
        Map<String, Boolean> decided = ctx.attribute(DECIDED);
        if (decided == null) {
            decided = new HashMap<>();
            ctx.attribute(DECIDED, decided);
        }
        return decided;
    }

    // ---------------------------------------------------------------- changing

    /**
     * Adds or changes a database flag. Audited as {@code flag.changed}.
     *
     * @return the flag as it is now
     * @throws HttpStatusException 400 for a bad name or value, 409 for a flag fixed in configuration
     */
    public FlagRule set(String name, FlagRule.Change change) {
        checkName(name);
        if (configured.containsKey(name)) {
            throw HttpStatusException.conflict("Flag " + name + " is set in configuration (marlin.flags." + name + "), so it's fixed for"
                + " this deployment. Change it there, or remove it there to change it at runtime.");
        }
        FlagRule.Change c = change == null ? new FlagRule.Change(null, null, null, null, null, null, null, null) : change;
        FlagRule current = store.all().stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
        int percentage = c.percentage() != null ? c.percentage() : current == null ? 0 : current.percentage();
        if (percentage < 0 || percentage > 100) {
            throw HttpStatusException.badRequest("A flag's percentage is from 0 to 100, not " + percentage + ".");
        }
        String by = RequestScope.find().flatMap(Principal::current).map(Principal::subject).orElse("");
        FlagRule updated = new FlagRule(name,
            c.description() != null ? c.description().strip() : current == null ? "" : current.description(),
            c.enabled() != null ? c.enabled() : current == null || current.enabled(),
            c.everyone() != null ? c.everyone() : current != null && current.everyone(),
            values(c.accounts(), current == null ? Set.of() : current.accounts()),
            values(c.roles(), current == null ? Set.of() : current.roles()),
            values(c.tenants(), current == null ? Set.of() : current.tenants()),
            percentage,
            c.client() != null ? c.client() : current == null || current.client(),
            FlagRule.Source.DATABASE, clock.instant(), by);
        if (updated.description().length() > 500) {
            throw HttpStatusException.badRequest("A flag's description is at most 500 characters.");
        }
        store.save(updated);
        loaded = Instant.MIN;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("enabled", updated.enabled());
        details.put("everyone", updated.everyone());
        details.put("percentage", updated.percentage());
        details.put("roles", String.join(",", updated.roles()));
        details.put("tenants", String.join(",", updated.tenants()));
        details.put("accounts", updated.accounts().size());
        Audit.success("flag.changed", name, details);
        return updated;
    }

    /**
     * Deletes a database flag, which is then off. Audited as {@code flag.deleted}.
     *
     * @return false when the database has no such flag
     * @throws HttpStatusException 409 for a flag fixed in configuration
     */
    public boolean remove(String name) {
        if (configured.containsKey(name)) {
            throw HttpStatusException.conflict("Flag " + name + " is set in configuration (marlin.flags." + name + "); remove it there.");
        }
        boolean deleted = store.delete(name);
        loaded = Instant.MIN;
        if (deleted) {
            Audit.success("flag.deleted", name, Map.of());
        }
        return deleted;
    }

    /** Whether a flag with this name is set anywhere, for startup warnings. */
    boolean known(String name) {
        return rule(name) != null;
    }

    static void checkName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw HttpStatusException.badRequest("\"" + name + "\" isn't a flag name. Use lower-case letters, digits, '-' and '_', such"
                + " as new-checkout.");
        }
    }

    private static Set<String> values(Set<String> given, Set<String> current) {
        if (given == null) {
            return current;
        }
        Set<String> out = new java.util.TreeSet<>();
        for (String v : given) {
            if (v == null || v.isBlank() || v.contains(",")) {
                throw HttpStatusException.badRequest("Flag accounts, roles and tenants are names without commas, not \"" + v + "\".");
            }
            out.add(v.strip());
        }
        return out;
    }

    /** Settings for {@link Flags}. */
    public static final class Builder {

        private final FlagStore store;
        private final Map<String, FlagRule> configured = new TreeMap<>();
        private Supplier<String> tenant = () -> null;
        private Clock clock = Clock.systemUTC();
        private Duration refreshEvery = Duration.ofSeconds(10);

        private Builder(FlagStore store) {
            if (store == null) {
                throw new IllegalArgumentException("Flags need a store for the flags that change at runtime: Flags.builder(new"
                    + " DatabaseFlagStore(db)), or new InMemoryFlagStore() without a database.");
            }
            this.store = store;
        }

        /**
         * Reads the flags under {@code marlin.flags}: {@code name: true} for everyone, or a map of
         * {@code enabled}, {@code everyone}, {@code accounts}, {@code roles}, {@code tenants},
         * {@code percentage}, {@code client} and {@code description}.
         *
         * @throws ConfigException for a setting that isn't one of those, or a value that can't work
         */
        public Builder fromConfig(Config config) {
            Map<String, List<String>> names = new LinkedHashMap<>();
            for (String key : config.keys()) {
                if (!key.startsWith("marlin.flags.")) {
                    continue;
                }
                String rest = key.substring("marlin.flags.".length());
                int end = rest.length();
                for (char stop : new char[]{'.', '['}) {
                    int at = rest.indexOf(stop);
                    if (at >= 0 && at < end) {
                        end = at;
                    }
                }
                String name = rest.substring(0, end);
                String setting = end == rest.length() ? "" : rest.substring(end + 1).replaceAll("\\[\\d+]$", "").replaceAll("^\\d+]\\.?", "");
                names.computeIfAbsent(name, n -> new ArrayList<>()).add(setting);
            }
            names.forEach((name, settings) -> configured.put(name, read(config, name, settings)));
            return this;
        }

        private static FlagRule read(Config config, String name, List<String> settings) {
            String at = "marlin.flags." + name;
            if (!NAME.matcher(name).matches()) {
                throw new ConfigException(at + ": \"" + name + "\" isn't a flag name. Use lower-case letters, digits, '-' and '_', such as"
                    + " new-checkout.");
            }
            if (settings.contains("")) {
                boolean on = config.getBoolean(at, false);
                return new FlagRule(name, "", true, on, Set.of(), Set.of(), Set.of(), 0, true, FlagRule.Source.CONFIG, null, "");
            }
            for (String setting : settings) {
                if (!SETTINGS.contains(setting)) {
                    throw new ConfigException(at + "." + setting + " isn't a flag setting. Use enabled, everyone, accounts, roles, tenants,"
                        + " percentage, client or description.");
                }
            }
            int percentage = config.getInt(at + ".percentage", 0);
            if (percentage < 0 || percentage > 100) {
                throw new ConfigException(at + ".percentage is " + percentage + "; use 0 to 100.");
            }
            return new FlagRule(name, config.getString(at + ".description", ""), config.getBoolean(at + ".enabled", true),
                config.getBoolean(at + ".everyone", false), Set.copyOf(config.getList(at + ".accounts")),
                Set.copyOf(config.getList(at + ".roles")), Set.copyOf(config.getList(at + ".tenants")), percentage,
                config.getBoolean(at + ".client", true), FlagRule.Source.CONFIG, null, "");
        }

        /** The current tenant, such as {@code tenants::current}, for {@code tenants} rules. */
        public Builder tenant(Supplier<String> tenant) {
            this.tenant = tenant;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** How often database flags are read again, so other instances' changes arrive; default 10 seconds. */
        public Builder refreshEvery(Duration refreshEvery) {
            this.refreshEvery = refreshEvery;
            return this;
        }

        public Flags build() {
            return new Flags(this);
        }
    }
}
