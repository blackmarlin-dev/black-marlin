package dev.blackmarlin.queue;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.queue.QueueStore.State;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Hands the app's {@link Worker} methods to its {@link Queues}, with the app's transactions so
 * jobs added in one wait for its commit. In dev mode it also serves the Dev UI's queue lists and
 * its Retry and Remove buttons.
 */
public final class QueueFeature implements Feature {

    /** The Dev UI sends this header with its buttons, so another site's page can't press them. */
    static final String DEV_HEADER = "X-Marlin-Dev";

    @Override
    public String name() {
        return "queue";
    }

    @Override
    public void install(MarlinApp app) {
        Optional<Workers> workers = app.container().find(Workers.class);
        Optional<Queues> found = app.container().find(Queues.class);
        if (found.isEmpty()) {
            if (workers.isPresent() && !workers.get().list().isEmpty()) {
                Workers.Definition<?> first = workers.get().list().getFirst();
                throw new IllegalStateException(first.source() + " works on queue " + first.queue() + ", but no module provides"
                    + " Queues. Provide one: @Provides static Queues queues(Config config) { return Queues.builder()"
                    + ".fromConfig(config).build(); }, or run marlin add queue.");
            }
            return;
        }
        Queues queues = found.get();
        queues.errors(app.errors());
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Transactions> transactions = app.container().all().values().stream()
            .filter(Transactions.class::isInstance).filter(seen::add).map(Transactions.class::cast).toList();
        queues.attach(workers.map(Workers::list).orElse(List.of()), transactions.size() == 1 ? transactions.getFirst() : null);

        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/queues", ctx -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (String name : queues.names()) {
                Map<String, Object> queue = new LinkedHashMap<>();
                queue.put("name", name);
                queue.put("worker", queues.worker(name).map(Workers.Definition::source).orElse(null));
                queue.put("concurrency", queues.concurrency(name));
                Map<String, Long> counts = new LinkedHashMap<>();
                queues.counts(name).forEach((state, n) -> counts.put(state.key(), n));
                queue.put("counts", counts);
                out.add(queue);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("store", queues.store().getClass().getSimpleName());
            body.put("queues", out);
            ctx.json(body);
        }, "marlin-queue#queues");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/queues/jobs", ctx -> {
            String name = queue(ctx, queues);
            String text = ctx.query("state").orElse("failed");
            State state;
            try {
                state = State.valueOf(text.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw HttpStatusException.badRequest("state is waiting, delayed, active, completed or failed, not " + text + ".");
            }
            int limit = Math.clamp(ctx.query("limit").map(Integer::parseInt).orElse(50), 1, 200);
            List<Map<String, Object>> jobs = new ArrayList<>();
            for (QueueStore.View v : queues.jobs(name, state, limit)) {
                Map<String, Object> job = new LinkedHashMap<>();
                job.put("id", v.id());
                job.put("state", v.state().key());
                job.put("payload", v.payload() != null && v.payload().length() > 2000 ? v.payload().substring(0, 2000) + "…" : v.payload());
                job.put("priority", v.priority());
                job.put("attempts", v.attempts());
                job.put("maxAttempts", v.maxAttempts());
                job.put("addedAt", text(v.addedAt()));
                job.put("runAt", text(v.runAt()));
                job.put("finishedAt", text(v.finishedAt()));
                job.put("error", v.error());
                jobs.add(job);
            }
            ctx.json(Map.of("queue", name, "state", state.key(), "jobs", jobs));
        }, "marlin-queue#jobs");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/queues/retry", ctx -> {
            String name = queue(ctx, queues);
            String id = id(ctx);
            if (!queues.retry(name, id)) {
                throw HttpStatusException.notFound("Queue " + name + " has no failed job " + id + ".");
            }
            ctx.status(202).json(Map.of("retried", id));
        }, "marlin-queue#retry");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/queues/remove", ctx -> {
            String name = queue(ctx, queues);
            String id = id(ctx);
            if (!queues.remove(name, id)) {
                throw HttpStatusException.notFound("Queue " + name + " has no job " + id + ".");
            }
            ctx.json(Map.of("removed", id));
        }, "marlin-queue#remove");
    }

    private static String queue(Context ctx, Queues queues) {
        String name = ctx.query("queue").orElseThrow(() -> HttpStatusException.badRequest("Name the queue: ?queue=..."));
        if (!queues.names().contains(name)) {
            throw HttpStatusException.notFound("There's no queue named " + name + ".");
        }
        return name;
    }

    private static String id(Context ctx) {
        if (ctx.header(DEV_HEADER).isEmpty()) {
            throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to change jobs; the Dev UI does.");
        }
        return ctx.query("id").orElseThrow(() -> HttpStatusException.badRequest("Name the job: ?id=..."));
    }

    private static String text(java.time.Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
