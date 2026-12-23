package dev.blackmarlin.locks;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Starts the app's {@link Leader} methods on its {@link Locks}, and in dev mode serves the Dev
 * UI's view of leaders and held locks.
 */
public final class LocksFeature implements Feature {

    @Override
    public String name() {
        return "locks";
    }

    @Override
    public void install(MarlinApp app) {
        List<Leaders.Definition> leaders = app.container().find(Leaders.class).map(Leaders::list).orElse(List.of());
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Locks> all = app.container().all().values().stream()
            .filter(Locks.class::isInstance).filter(seen::add).map(Locks.class::cast).toList();
        if (all.size() > 1) {
            throw new IllegalStateException("The app provides " + all.size() + " Locks, so leaders and jobs can't tell which to"
                + " use. Keep one @Provides Locks method.");
        }
        if (all.isEmpty()) {
            if (!leaders.isEmpty()) {
                Leaders.Definition first = leaders.getFirst();
                throw new IllegalStateException(first.source() + " is the @Leader of " + first.name() + ", but no module provides"
                    + " Locks. Run marlin add locks, or provide one: @Provides static Locks locks(Db db) { return"
                    + " Locks.of(new DatabaseLocks(db)); }.");
            }
            return;
        }
        Locks locks = all.getFirst();
        LeaderRunner runner = null;
        if (!leaders.isEmpty()) {
            runner = new LeaderRunner(app.config(), locks, leaders);
            app.container().register(LeaderRunner.class, runner);
        }

        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        Optional<LeaderRunner> running = Optional.ofNullable(runner);
        app.internalRoute(HttpMethod.GET, "/_marlin/api/locks", ctx -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("instance", locks.instance());
            out.put("store", locks.store().getClass().getSimpleName());
            out.put("leadersEnabled", running.map(LeaderRunner::enabled).orElse(null));
            out.put("leaders", running.map(LeaderRunner::status).orElse(List.of()));
            List<Map<String, Object>> held = new ArrayList<>();
            for (Lock lock : locks.held().stream().sorted(java.util.Comparator.comparing(Lock::name)).toList()) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", lock.name());
                one.put("token", lock.token());
                one.put("leaseMs", lock.lease().toMillis());
                one.put("held", lock.isHeld());
                held.add(one);
            }
            out.put("held", held);
            ctx.json(out);
        }, "marlin-locks#locks");
    }
}
