package dev.blackmarlin.access;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.access.AccessGroup;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.access.AccessSource;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Broadcast;
import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Roles, permissions and stored groups from the database, on top of what the caller's token
 * says. A caller holds:
 *
 * <ul>
 *   <li>the token's roles, plus the roles granted to their subject in {@code marlin_user_roles};
 *   <li>every role those inherit through {@code marlin_role_inherits};
 *   <li>the token's permissions, plus the permissions of all those roles, directly or through
 *       permission groups granted to them.
 * </ul>
 *
 * <p>Results are cached per caller for {@code marlin.access.cache-ttl} (default 30 seconds).
 * Changes made through {@link #admin()} clear the cache at once, on every instance when the app
 * has a shared {@code Broadcast} (marlin-redis); otherwise other instances see them when their
 * cache expires. At startup the names the code uses are inserted into
 * {@code marlin_roles}, {@code marlin_permissions} and {@code marlin_groups}, so admin screens can
 * list them. {@code marlin add access} writes the migration with these tables.
 *
 * <pre>{@code
 * @Provides
 * static DatabaseAccessSource access(Db db, Config config) {
 *     return DatabaseAccessSource.builder(db).fromConfig(config).build();
 * }
 * }</pre>
 */
public final class DatabaseAccessSource implements AccessSource, Lifecycle, Broadcast.Subscriber {

    /** The channel invalidations go out on. */
    public static final String CHANNEL = "marlin.access.invalidate";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.access");

    private record Grants(Set<String> roles, Set<String> permissions) {
    }

    private record Cached<T>(T value, Instant expires) {
    }

    private final Db db;
    private final Duration ttl;
    private final boolean syncNames;
    private final AccessNames names;
    private final Clock clock;
    private final Map<String, Cached<Grants>> callers = new ConcurrentHashMap<>();
    private final Map<String, Cached<Set<String>>> members = new ConcurrentHashMap<>();
    private final AccessAdmin admin;
    private final List<RolesChanged> rolesChanged;
    private volatile Broadcast broadcast;

    private DatabaseAccessSource(Builder b) {
        this.db = b.db;
        this.ttl = b.ttl;
        this.syncNames = b.syncNames;
        this.names = b.names != null ? b.names : AccessNames.fromClassPath(DatabaseAccessSource.class.getClassLoader());
        this.clock = b.clock;
        this.rolesChanged = List.copyOf(b.rolesChanged);
        this.admin = new AccessAdmin(db, names, this);
    }

    public static Builder builder(Db db) {
        return new Builder(db);
    }

    /** Grants and revokes roles, permissions and stored group members. */
    public AccessAdmin admin() {
        return admin;
    }

    /** The roles, permissions and groups the code names. */
    public AccessNames names() {
        return names;
    }

    @Override
    public Principal resolve(Principal caller) {
        String key = caller.subject() + "\u0000" + String.join(",", new TreeSet<>(caller.roles()));
        Grants grants = cached(callers, key, () -> load(caller));
        Set<String> roles = new LinkedHashSet<>(caller.roles());
        roles.addAll(grants.roles());
        Set<String> permissions = new LinkedHashSet<>(caller.permissions());
        permissions.addAll(grants.permissions());
        return new Principal(caller.subject(), roles, permissions, caller.claims());
    }

    @Override
    public boolean storesGroups() {
        return true;
    }

    @Override
    public Set<String> members(AccessGroup group, AccessRule.Kind kind) {
        return storedMembers(group.name(), kind == AccessRule.Kind.ROLE ? "role" : "permission");
    }

    /** Tells the {@link RolesChanged} listeners the subject's roles now; a failing listener is logged. */
    void rolesChanged(String subject) {
        if (rolesChanged.isEmpty()) {
            return;
        }
        List<String> roles = admin.rolesOf(subject);
        for (RolesChanged listener : rolesChanged) {
            try {
                listener.changed(subject, roles);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "A RolesChanged listener failed for " + subject + ": " + e.getMessage()
                    + ". The roles were changed; the listener runs again on the next change to them.", e);
            }
        }
    }

    /** Forgets what was loaded for one caller, on every instance, so their next request reads the database. */
    public void invalidate(String subject) {
        forget(subject);
        Broadcast shared = broadcast;
        if (shared != null) {
            shared.publish(CHANNEL, "s:" + subject);
        }
    }

    /** Forgets everything loaded so far, on every instance. */
    public void invalidateAll() {
        forgetAll();
        Broadcast shared = broadcast;
        if (shared != null) {
            shared.publish(CHANNEL, "*");
        }
    }

    /** Called by MarlinApp at startup: hears other instances' invalidations. */
    @Override
    public void connect(Broadcast broadcast) {
        broadcast.subscribe(CHANNEL, new Broadcast.Listener() {
            @Override
            public void onMessage(String message) {
                if (message.startsWith("s:")) {
                    forget(message.substring(2));
                } else {
                    forgetAll();
                }
            }

            @Override
            public void onGap() {
                forgetAll();
            }
        });
        this.broadcast = broadcast;
    }

    private void forget(String subject) {
        callers.keySet().removeIf(key -> key.startsWith(subject + "\u0000"));
    }

    private void forgetAll() {
        callers.clear();
        members.clear();
    }

    @Override
    public void onStart() {
        if (!syncNames) {
            return;
        }
        try {
            for (String role : names.roles()) {
                insertMissing("insert into marlin_roles (name) select cast(? as varchar(200)) where not exists"
                    + " (select 1 from marlin_roles where name = ?)", role, role);
            }
            for (String permission : names.permissions()) {
                insertMissing("insert into marlin_permissions (name) select cast(? as varchar(200)) where not exists"
                    + " (select 1 from marlin_permissions where name = ?)", permission, permission);
            }
            for (AccessNames.Group group : names.groups().values()) {
                int updated = db.update("update marlin_groups set stored = ? where name = ? and kind = ?",
                    group.stored(), group.name(), group.kind());
                if (updated == 0) {
                    db.update("insert into marlin_groups (name, kind, stored) values (?, ?, ?)", group.name(), group.kind(),
                        group.stored());
                }
            }
        } catch (DataException e) {
            throw new DataException("Can't write the access names to the database: " + e.getMessage() + ". Check that the"
                + " marlin-access migration ran (`marlin add access` writes it to db/migration), or turn this off with"
                + " marlin.access.sync: false.", e);
        }
        LOG.log(System.Logger.Level.DEBUG, () -> "Access names in the database: " + names.roles().size() + " roles, "
            + names.permissions().size() + " permissions, " + names.groups().size() + " groups");
    }

    private void insertMissing(String sql, Object... params) {
        db.update(sql, params);
    }

    private Grants load(Principal caller) {
        Set<String> roles = new LinkedHashSet<>(caller.roles());
        roles.addAll(db.query("select role from marlin_user_roles where subject = ?", row -> row.getString(1), caller.subject()));
        Deque<String> todo = new ArrayDeque<>(roles);
        while (!todo.isEmpty()) {
            for (String inherited : db.query("select inherits from marlin_role_inherits where role = ?", row -> row.getString(1),
                    todo.pop())) {
                if (roles.add(inherited)) {
                    todo.add(inherited);
                }
            }
        }
        Set<String> permissions = new LinkedHashSet<>();
        if (!roles.isEmpty()) {
            String in = roles.stream().map(r -> "?").collect(Collectors.joining(", "));
            Object[] params = roles.toArray();
            permissions.addAll(db.query("select permission from marlin_role_permissions where role in (" + in + ")",
                row -> row.getString(1), params));
            for (String group : db.query("select group_name from marlin_role_permission_groups where role in (" + in + ")",
                    row -> row.getString(1), params)) {
                permissions.addAll(permissionGroupMembers(group));
            }
        }
        return new Grants(Set.copyOf(roles), Set.copyOf(permissions));
    }

    private Collection<String> permissionGroupMembers(String group) {
        return names.group("permission", group)
            .filter(g -> !g.stored())
            .<Collection<String>>map(AccessNames.Group::members)
            .orElseGet(() -> storedMembers(group, "permission"));
    }

    private Set<String> storedMembers(String group, String kind) {
        return cached(members, kind + ":" + group, () -> Set.copyOf(db.query(
            "select member from marlin_group_members where group_name = ? and kind = ?", row -> row.getString(1), group, kind)));
    }

    private <T> T cached(Map<String, Cached<T>> cache, String key, Supplier<T> load) {
        Instant now = clock.instant();
        Cached<T> hit = cache.get(key);
        if (hit != null && hit.expires().isAfter(now)) {
            return hit.value();
        }
        T value = load.get();
        if (!ttl.isZero()) {
            cache.put(key, new Cached<>(value, now.plus(ttl)));
        }
        return value;
    }

    public static final class Builder {
        private final Db db;
        private Duration ttl = Duration.ofSeconds(30);
        private boolean syncNames = true;
        private AccessNames names;
        private Clock clock = Clock.systemUTC();
        private final List<RolesChanged> rolesChanged = new java.util.ArrayList<>();

        private Builder(Db db) {
            this.db = Objects.requireNonNull(db, "db");
        }

        /** How long a caller's roles and permissions are reused. Zero reads the database on every request. */
        public Builder cacheTtl(Duration ttl) {
            if (ttl.isNegative()) {
                throw new IllegalArgumentException("cacheTtl can't be negative; use Duration.ZERO to turn caching off.");
            }
            this.ttl = ttl;
            return this;
        }

        /** Whether to insert the names the code uses at startup. On by default. */
        public Builder syncNames(boolean sync) {
            this.syncNames = sync;
            return this;
        }

        /** Reads {@code marlin.access.cache-ttl} and {@code marlin.access.sync}. */
        public Builder fromConfig(Config config) {
            return cacheTtl(config.getDuration("marlin.access.cache-ttl", ttl))
                .syncNames(config.getBoolean("marlin.access.sync", syncNames));
        }

        /** The names to use instead of the class path's metadata; for tests. */
        public Builder names(AccessNames names) {
            this.names = names;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /** Tells the listener whenever {@code admin().grantRole} or {@code revokeRole} changes a subject's roles. */
        public Builder onRolesChanged(RolesChanged listener) {
            this.rolesChanged.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public DatabaseAccessSource build() {
            return new DatabaseAccessSource(this);
        }
    }

    static List<String> sorted(Collection<String> values) {
        return values.stream().sorted().toList();
    }
}
