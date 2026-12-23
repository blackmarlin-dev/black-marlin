package dev.blackmarlin.scheduler;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.locks.Locks;
import java.time.Clock;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Starts the {@link Scheduler} when the app has jobs, with the app's {@link JobLock} if one is
 * provided. In dev mode it also serves the Dev UI's job list and its "Run now" button.
 */
public final class SchedulerFeature implements Feature {

    /** The Dev UI sends this header with "Run now", so another site's page can't start jobs. */
    static final String DEV_HEADER = "X-Marlin-Dev";

    @Override
    public String name() {
        return "scheduler";
    }

    @Override
    public void install(MarlinApp app) {
        Optional<Jobs> jobs = app.container().find(Jobs.class);
        if (jobs.isEmpty()) {
            return;
        }
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<JobLock> locks = app.container().all().values().stream()
            .filter(JobLock.class::isInstance).filter(seen::add).map(JobLock.class::cast).toList();
        if (locks.size() > 1) {
            throw new IllegalStateException("Jobs can use one JobLock, but " + locks.stream().map(l -> l.getClass().getSimpleName()).toList()
                + " are provided. Keep one provider.");
        }
        Set<Object> seenLocks = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Locks> appLocks = app.container().all().values().stream()
            .filter(Locks.class::isInstance).filter(seenLocks::add).map(Locks.class::cast).toList();
        Scheduler scheduler = new Scheduler(app.config(), jobs.get().list(), locks.isEmpty() ? null : locks.getFirst(),
            appLocks.size() == 1 ? appLocks.getFirst() : null, Clock.systemUTC());
        app.container().register(Scheduler.class, scheduler);

        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/jobs", ctx -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", scheduler.enabled());
            out.put("lock", scheduler.lock() == null ? null : scheduler.lock().getClass().getSimpleName());
            out.put("overlapLock", scheduler.locks() == null ? null : scheduler.locks().store().getClass().getSimpleName());
            out.put("jobs", scheduler.status());
            ctx.json(out);
        }, "marlin-scheduler#jobs");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/jobs/run", ctx -> {
            if (ctx.header(DEV_HEADER).isEmpty()) {
                throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to start a job; the Dev UI does.");
            }
            String name = ctx.query("name").orElseThrow(() -> HttpStatusException.badRequest("Name the job: ?name=..."));
            boolean started = scheduler.runNow(name)
                .orElseThrow(() -> HttpStatusException.notFound("There's no job named " + name + "."));
            if (!started) {
                throw HttpStatusException.conflict("Job " + name + " is running; wait for it to finish.");
            }
            ctx.status(202).json(Map.of("started", name));
        }, "marlin-scheduler#run");
    }
}
