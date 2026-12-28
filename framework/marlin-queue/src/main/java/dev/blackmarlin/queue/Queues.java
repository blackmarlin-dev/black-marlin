package dev.blackmarlin.queue;

import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.queue.QueueStore.Claimed;
import dev.blackmarlin.queue.QueueStore.NewJob;
import dev.blackmarlin.queue.QueueStore.State;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The app's queues: add jobs with {@link #of}, and the {@link Worker} methods run them. Provide
 * one in a module, with the store that keeps the jobs:
 *
 * <pre>{@code
 * @Provides
 * static Queues queues(Config config, Redis redis) {
 *     return Queues.builder().fromConfig(config).store(new RedisQueueStore(redis)).build();
 * }
 * }</pre>
 *
 * <p>Without a store, jobs are kept in memory: fine for development and tests, but they're lost
 * when the app stops and each instance has its own.
 *
 * <p>Each queue reads {@code marlin.queues.<name>.*}: {@code attempts} (3), {@code backoff}
 * ({@code exponential 1s}), {@code concurrency} (the {@code @Worker}'s), {@code lease} (30s),
 * {@code poll-interval} (1s), {@code keep-completed} (100) and {@code keep-failed} (1000).
 */
public final class Queues implements Lifecycle, dev.blackmarlin.core.metrics.MetricsSource {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.queue");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final String STALLED = "The instance running this job stopped before it finished (its lease ran out).";

    /** One queue's settings. {@code concurrency} is null when config doesn't set it. */
    record Settings(int attempts, String backoff, Integer concurrency, Duration lease, Duration poll, int keepCompleted,
                    int keepFailed) {
    }

    private record Running(String queue, String id, Thread thread) {
    }

    private final QueueStore store;
    private final Config config;
    private final Clock clock;
    private final boolean tracing;
    private final String owner = Instances.id();
    private final Map<String, Class<?>> types = new ConcurrentHashMap<>();
    private final Map<String, String> typeSources = new ConcurrentHashMap<>();
    private final Map<String, Settings> settings = new ConcurrentHashMap<>();
    private final Map<String, Semaphore> wakeups = new ConcurrentHashMap<>();
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastClaimWarning = new ConcurrentHashMap<>();
    private final List<Workers.Definition<?>> workers = new CopyOnWriteArrayList<>();
    /** Which failures aren't retried: PermanentFailure, and the app's @NotRetryable classes once attached. */
    private volatile dev.blackmarlin.core.errors.Errors errors = withPermanentFailure(new dev.blackmarlin.core.errors.Errors());
    private final List<Thread> slots = new ArrayList<>();
    private volatile Transactions transactions;
    private volatile boolean stopping;
    private boolean started;
    private ScheduledExecutorService maintenance;
    private Instant lastTrim = Instant.EPOCH;

    private Queues(Builder b) {
        this.store = b.store == null ? new InMemoryQueueStore() : b.store;
        this.config = b.config;
        this.clock = b.clock;
        this.tracing = b.config == null || b.config.getBoolean(TraceContext.ENABLED, true);
    }

    public static Builder builder() {
        return new Builder();
    }

    // ---------------------------------------------------------------- adding jobs

    /**
     * The queue named {@code name}, carrying {@code type} payloads.
     *
     * @throws IllegalArgumentException when the name isn't valid, or the queue carries another type
     */
    public <T> Queue<T> of(String name, Class<T> type) {
        checkName(name);
        declare(name, type, "Queues.of(\"" + name + "\", " + type.getSimpleName() + ".class)");
        settings(name);
        return new Queue<>(this, name, type);
    }

    String add(Queue.Add<?> a) {
        String name = a.queue.name();
        Settings s = settings(name);
        Instant now = clock.instant();
        Instant runAt = a.runAt != null ? a.runAt : a.delay != null ? now.plus(a.delay) : now;
        String id = a.id != null ? a.id : UUID.randomUUID().toString();
        NewJob job = new NewJob(name, id, Json.write(a.payload), a.priority, a.attempts > 0 ? a.attempts : s.attempts(),
            a.backoff != null ? a.backoff : s.backoff(), runAt, now, trace());
        Transactions tx = transactions;
        if (store.transactional()) {
            store.add(job);
            afterCommit(tx, () -> wake(name));
        } else {
            afterCommit(tx, () -> {
                store.add(job);
                wake(name);
            });
        }
        return id;
    }

    private static void afterCommit(Transactions tx, Runnable action) {
        if (tx == null) {
            action.run();
        } else {
            tx.afterCommit(action);
        }
    }

    private void wake(String name) {
        Semaphore wake = wakeups.get(name);
        if (wake != null && wake.availablePermits() == 0) {
            wake.release();
        }
    }

    // ---------------------------------------------------------------- looking at queues

    /** The queues this app adds to or works on, by name. */
    public List<String> names() {
        return List.copyOf(new TreeSet<>(types.keySet()));
    }

    // Set when the app registers metrics.
    private volatile dev.blackmarlin.core.metrics.Metrics metrics;
    // Counts read for metrics, per queue, so a scrape asks the store once per queue at most every few seconds.
    private final Map<String, CountsRead> countsRead = new java.util.concurrent.ConcurrentHashMap<>();

    private record CountsRead(long at, Map<State, Long> counts) {
    }

    @Override
    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        this.metrics = metrics;
        for (String name : names()) {
            for (State state : State.values()) {
                metrics.gauge("queue.jobs", "Jobs in the queue, by state", "", () -> countsForMetrics(name).getOrDefault(state, 0L),
                    "queue", name, "state", state.key());
            }
        }
    }

    private Map<State, Long> countsForMetrics(String name) {
        long now = System.nanoTime();
        CountsRead read = countsRead.get(name);
        if (read == null || now - read.at() > 5_000_000_000L) {
            Map<State, Long> counts;
            try {
                counts = counts(name);
            } catch (RuntimeException e) {
                counts = Map.of();
            }
            read = new CountsRead(now, counts);
            countsRead.put(name, read);
        }
        return read.counts();
    }

    /** Counts a finished run and times it. */
    private void ran(String queue, String outcome, long startedNanos) {
        dev.blackmarlin.core.metrics.Metrics m = metrics;
        if (m != null) {
            m.timer("queue.job.runs", "Job runs, by queue and outcome (completed, retried, failed)", "queue", queue, "outcome", outcome)
                .recordNanos(System.nanoTime() - startedNanos);
        }
    }

    /** How many jobs of queue {@code name} are in each state. */
    public Map<State, Long> counts(String name) {
        return store.counts(name, clock.instant());
    }

    /** Up to {@code limit} jobs of queue {@code name} in {@code state}. */
    public List<QueueStore.View> jobs(String name, State state, int limit) {
        return store.list(name, state, limit, clock.instant());
    }

    /** Runs a failed job again, with its attempts reset; false when there's no such failed job. */
    public boolean retry(String name, String id) {
        boolean requeued = store.requeue(name, id, clock.instant());
        if (requeued) {
            wake(name);
        }
        return requeued;
    }

    /** Deletes a job; false when there's no such job. A running job finishes, but isn't recorded. */
    public boolean remove(String name, String id) {
        return store.remove(name, id);
    }

    /** The worker method of queue {@code name}, if this app has one. */
    public Optional<Workers.Definition<?>> worker(String name) {
        return workers.stream().filter(w -> w.queue().equals(name)).findFirst();
    }

    /** How many jobs of queue {@code name} this instance runs at once. */
    public int concurrency(String name) {
        Settings s = settings(name);
        return worker(name).map(w -> s.concurrency() != null ? s.concurrency() : w.concurrency()).orElse(0);
    }

    public QueueStore store() {
        return store;
    }

    /**
     * Waits until no job is waiting or running in any queue. Jobs delayed to later, retries waiting
     * for their backoff included, don't count. For tests:
     * {@code assertTrue(queues.awaitIdle(Duration.ofSeconds(5)))}.
     *
     * @return false when {@code timeout} passed first
     */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (idle()) {
                return true;
            }
            Thread.sleep(10);
        }
        return idle();
    }

    private boolean idle() {
        if (!running.isEmpty()) {
            return false;
        }
        for (String name : names()) {
            Map<State, Long> counts = counts(name);
            if (counts.getOrDefault(State.WAITING, 0L) > 0 || counts.getOrDefault(State.ACTIVE, 0L) > 0) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- workers

    /**
     * Uses the app's error rules (ADR 0051): a job whose worker throws a {@code @NotRetryable}
     * exception fails at once, as one that throws {@link PermanentFailure} does. marlin-queue's
     * feature calls this when the app starts.
     *
     * @param errors the app's error rules
     */
    public void errors(dev.blackmarlin.core.errors.Errors errors) {
        this.errors = withPermanentFailure(errors);
    }

    private static dev.blackmarlin.core.errors.Errors withPermanentFailure(dev.blackmarlin.core.errors.Errors errors) {
        errors.notRetryable(PermanentFailure.class);
        return errors;
    }

    /**
     * Takes the app's worker methods, and the transactions that adding a job waits for. Called by
     * marlin-queue's feature before the app starts.
     */
    public void attach(List<Workers.Definition<?>> definitions, Transactions transactions) {
        for (Workers.Definition<?> w : definitions) {
            add(w);
        }
        this.transactions = transactions;
    }

    /**
     * Works on queue {@code queue} with {@code handler}: for modules that bring their own worker,
     * such as marlin-mail's. Apps put {@link Worker} on a method instead. Before the app starts the
     * worker joins the others; after, it starts at once.
     *
     * @param source      where the worker comes from, for messages and the Dev UI
     * @param concurrency jobs run at once on this instance, unless config sets it
     * @throws IllegalStateException when the queue already has a worker
     */
    public synchronized <T> void worker(String queue, Class<T> type, Workers.Handler<T> handler, String source, int concurrency) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("A worker runs at least 1 job at once, not " + concurrency + ".");
        }
        Workers.Definition<T> w = new Workers.Definition<>(queue, type, handler, source, concurrency);
        add(w);
        if (started && !stopping) {
            startSlots(w);
            startMaintenance();
        }
    }

    private synchronized void add(Workers.Definition<?> w) {
        checkName(w.queue());
        Optional<Workers.Definition<?>> existing = worker(w.queue());
        if (existing.isPresent()) {
            throw new IllegalStateException("Queue " + w.queue() + " has two workers: " + existing.get().source() + " and "
                + w.source() + ". A queue has one worker; use another queue for the other.");
        }
        declare(w.queue(), w.type(), w.source());
        settings(w.queue());
        workers.add(w);
    }

    @Override
    public synchronized void onStart() {
        started = true;
        List<String> working = new ArrayList<>();
        for (Workers.Definition<?> w : workers) {
            int n = startSlots(w);
            if (n > 0) {
                working.add(w.queue() + (n == 1 ? "" : " (" + n + " at once)"));
            }
        }
        if (store instanceof InMemoryQueueStore && !types.isEmpty()) {
            boolean production = config != null && config.hasProfile("prod");
            LOG.log(production ? System.Logger.Level.WARNING : System.Logger.Level.DEBUG, "Queue jobs are kept in memory: they're"
                + " lost when the app stops, and each instance has its own. Provide Queues with a RedisQueueStore or"
                + " DatabaseQueueStore (marlin add queue does).");
        }
        if (working.isEmpty()) {
            return;
        }
        LOG.log(System.Logger.Level.INFO, "Working on " + (working.size() == 1 ? "queue " : "queues ") + String.join(", ", working)
            + " (" + store.getClass().getSimpleName() + ")");
        startMaintenance();
    }

    /** Starts the worker's slots; how many. */
    private int startSlots(Workers.Definition<?> w) {
        int n = concurrency(w.queue());
        Settings s = settings(w.queue());
        Semaphore wake = wakeups.computeIfAbsent(w.queue(), k -> new Semaphore(0));
        for (int i = 1; i <= n; i++) {
            slots.add(Thread.ofVirtual().name("marlin-queue-" + w.queue() + "-" + i).start(() -> loop(w, s, wake)));
        }
        return Math.max(n, 0);
    }

    /** Leases, reclaims and trims, at a third of the shortest lease; once workers exist. */
    private void startMaintenance() {
        if (workers.isEmpty()) {
            return;
        }
        if (maintenance != null) {
            maintenance.shutdown();
        }
        Duration lease = workers.stream().map(w -> settings(w.queue()).lease()).min(Duration::compareTo).orElseThrow();
        long period = Math.clamp(lease.toMillis() / 3, 100, 10_000);
        maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "marlin-queue");
            t.setDaemon(true);
            return t;
        });
        maintenance.scheduleWithFixedDelay(this::maintain, period, period, TimeUnit.MILLISECONDS);
    }

    private void loop(Workers.Definition<?> worker, Settings s, Semaphore wake) {
        String queue = worker.queue();
        while (!stopping) {
            Optional<Claimed> next;
            try {
                Instant now = clock.instant();
                next = store.claim(queue, now, now.plus(s.lease()), owner);
            } catch (RuntimeException e) {
                Instant now = clock.instant();
                Instant last = lastClaimWarning.get(queue);
                if (last == null || last.plusSeconds(60).isBefore(now)) {
                    lastClaimWarning.put(queue, now);
                    LOG.log(System.Logger.Level.WARNING, "Couldn't take jobs from queue " + queue + ": " + e.getMessage()
                        + ". Trying again every " + s.poll().toMillis() + " ms; check the " + store.getClass().getSimpleName()
                        + "'s connection.");
                }
                pause(wake, s.poll());
                continue;
            }
            if (next.isEmpty()) {
                pause(wake, s.poll());
                continue;
            }
            run(worker, next.get());
        }
    }

    private static void pause(Semaphore wake, Duration poll) {
        try {
            wake.tryAcquire(poll.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The trace a job added now keeps, so its worker continues it (ADR 0076); null with tracing off. */
    private String trace() {
        if (!tracing) {
            return null;
        }
        return TraceContext.current()
            .map(t -> t.traceState() == null ? t.traceparent() : t.traceparent() + " " + t.traceState())
            .orElse(null);
    }

    /** The trace a claimed job runs in: the one it was added in, as a new span, or a new one. */
    private TraceContext trace(Claimed job) {
        if (!tracing) {
            return null;
        }
        String stored = job.trace();
        if (stored == null) {
            return TraceContext.start();
        }
        int space = stored.indexOf(' ');
        return space < 0
            ? TraceContext.continuedOrStarted(stored, null)
            : TraceContext.continuedOrStarted(stored.substring(0, space), stored.substring(space + 1));
    }

    private <T> void run(Workers.Definition<T> worker, Claimed job) {
        String key = job.queue() + "\n" + job.id();
        running.put(key, new Running(job.queue(), job.id(), Thread.currentThread()));
        try {
            T payload;
            try {
                payload = Json.read(job.payload(), worker.type());
            } catch (RuntimeException e) {
                String error = "The payload isn't a " + worker.type().getSimpleName() + ": " + e.getMessage();
                record(job, "fail it", () -> store.fail(job.queue(), job.id(), owner, clock.instant(), error));
                LOG.log(System.Logger.Level.ERROR, "Job " + job.id() + " of queue " + job.queue() + " failed without running: "
                    + error + ". It isn't retried; fix the payload type and retry it from the failed list.");
                return;
            }
            long started = System.nanoTime();
            try {
                T work = payload;
                TraceContext.runIn(trace(job), () -> {
                    worker.handler().handle(work, new QueueJob(job.queue(), job.id(), job.attempt(), job.maxAttempts(), job.addedAt()));
                    return null;
                });
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable failure) {
                boolean retried = errors.retryable(failure) && job.attempt() < job.maxAttempts();
                if (!stopping) {
                    ran(job.queue(), retried ? "retried" : "failed", started);
                }
                failed(job, failure);
                return;
            }
            ran(job.queue(), "completed", started);
            record(job, "mark it complete", () -> {
                if (!store.complete(job.queue(), job.id(), owner, clock.instant())) {
                    LOG.log(System.Logger.Level.WARNING, "Job " + job.id() + " of queue " + job.queue() + " finished after this"
                        + " instance lost it (its lease ran out), so another instance may run it too. Raise marlin.queues."
                        + job.queue() + ".lease if the store is slow to answer.");
                }
                return true;
            });
        } finally {
            running.remove(key);
            Thread.interrupted();
        }
    }

    private void failed(Claimed job, Throwable failure) {
        Instant now = clock.instant();
        if (stopping && (failure instanceof InterruptedException || Thread.currentThread().isInterrupted())) {
            record(job, "put it back", () -> store.release(job.queue(), job.id(), owner, now, now,
                "The app stopped while this job ran."));
            LOG.log(System.Logger.Level.INFO, "Job " + job.id() + " of queue " + job.queue() + " was stopped by shutdown; it runs again.");
            return;
        }
        String error = describe(failure);
        if (!errors.retryable(failure)) {
            record(job, "fail it", () -> store.fail(job.queue(), job.id(), owner, now, error));
            LOG.log(System.Logger.Level.ERROR, "Job " + job.id() + " of queue " + job.queue() + " failed for good on attempt "
                + job.attempt() + ", without retries" + (failure instanceof PermanentFailure ? ""
                    : " (" + failure.getClass().getSimpleName() + " isn't retryable)") + ": " + failure.getMessage()
                + " It stays in the failed list until it's retried or removed.");
            return;
        }
        if (job.attempt() < job.maxAttempts()) {
            Backoff backoff = Optional.ofNullable(Backoff.parse(job.backoff())).orElse(new Backoff(true, Duration.ofSeconds(1)));
            Duration wait = backoff.after(job.attempt());
            record(job, "schedule its retry", () -> store.release(job.queue(), job.id(), owner, now.plus(wait), now, error));
            LOG.log(System.Logger.Level.WARNING, "Job " + job.id() + " of queue " + job.queue() + " failed (attempt " + job.attempt()
                + " of " + job.maxAttempts() + "); it runs again in " + wait.toMillis() + " ms: " + failure);
        } else {
            record(job, "fail it", () -> store.fail(job.queue(), job.id(), owner, now, error));
            LOG.log(System.Logger.Level.ERROR, "Job " + job.id() + " of queue " + job.queue() + " failed on its last attempt ("
                + job.attempt() + " of " + job.maxAttempts() + "). It stays in the failed list until it's retried or removed.", failure);
        }
    }

    private interface StoreCall {
        boolean run();
    }

    private void record(Claimed job, String what, StoreCall call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Job " + job.id() + " of queue " + job.queue() + " ran, but couldn't " + what + ": "
                + e.getMessage() + ". It runs again when its lease ends.");
        }
    }

    /** The failure and the first lines of its stack, for the failed list. */
    private static String describe(Throwable failure) {
        StringBuilder s = new StringBuilder(String.valueOf(failure));
        StackTraceElement[] stack = failure.getStackTrace();
        for (int i = 0; i < Math.min(stack.length, 8); i++) {
            s.append("\n\tat ").append(stack[i]);
        }
        return s.length() > 4000 ? s.substring(0, 4000) : s.toString();
    }

    private void maintain() {
        Instant now = clock.instant();
        Map<String, List<String>> held = running.values().stream()
            .collect(Collectors.groupingBy(Running::queue, Collectors.mapping(Running::id, Collectors.toList())));
        held.forEach((queue, ids) -> {
            try {
                store.extend(queue, ids, now.plus(settings(queue).lease()), owner);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't extend the leases of running jobs of queue " + queue + ": " + e.getMessage()
                    + ". If this lasts past marlin.queues." + queue + ".lease, other instances may run them too.");
            }
        });
        boolean trim = lastTrim.plusSeconds(30).isBefore(now);
        for (Workers.Definition<?> w : workers) {
            Settings s = settings(w.queue());
            try {
                int reclaimed = store.reclaim(w.queue(), now, STALLED);
                if (reclaimed > 0) {
                    LOG.log(System.Logger.Level.INFO, "Took back " + reclaimed + (reclaimed == 1 ? " job" : " jobs") + " of queue "
                        + w.queue() + " from an instance that stopped while running them.");
                    wake(w.queue());
                }
                if (trim) {
                    store.trim(w.queue(), s.keepCompleted(), s.keepFailed());
                }
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "Queue upkeep failed for " + w.queue() + ": " + e.getMessage());
            }
        }
        if (trim) {
            lastTrim = now;
        }
    }

    @Override
    public void onStop() {
        List<Thread> threads;
        synchronized (this) {
            stopping = true;
            if (!started) {
                return;
            }
            threads = List.copyOf(slots);
        }
        wakeups.values().forEach(w -> w.release(slots.size() + 1));
        Duration grace = config == null ? Duration.ofSeconds(10) : config.getDuration("marlin.server.shutdown-grace", Duration.ofSeconds(10));
        long deadline = System.nanoTime() + grace.toNanos();
        try {
            for (Thread t : threads) {
                t.join(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
            }
            List<Thread> late = threads.stream().filter(Thread::isAlive).toList();
            if (!late.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, late.size() + " queue " + (late.size() == 1 ? "job was" : "jobs were")
                    + " still running after " + grace.toSeconds() + "s of shutdown; interrupting. They run again later."
                    + " Raise marlin.server.shutdown-grace to give jobs longer.");
                late.forEach(Thread::interrupt);
                for (Thread t : late) {
                    t.join(Duration.ofSeconds(1));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (maintenance != null) {
                maintenance.shutdownNow();
            }
        }
    }

    // ---------------------------------------------------------------- settings

    private static void checkName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("\"" + name + "\" isn't a queue name. Use letters, digits, '.', '_' and '-',"
                + " such as emails or billing.invoices.");
        }
    }

    private void declare(String name, Class<?> type, String where) {
        Class<?> existing = types.putIfAbsent(name, type);
        if (existing != null && existing != type) {
            throw new IllegalArgumentException("Queue " + name + " carries " + existing.getSimpleName() + " (" + typeSources.get(name)
                + "), not " + type.getSimpleName() + " (" + where + "). A queue has one payload type; use another queue.");
        }
        if (existing == null || where.contains("#")) {
            typeSources.put(name, where);
        }
    }

    Settings settings(String name) {
        return settings.computeIfAbsent(name, n -> {
            String p = "marlin.queues." + n + ".";
            int attempts = number(p + "attempts", 3, 1);
            String backoff = text(p + "backoff", "exponential 1s");
            if (Backoff.parse(backoff) == null) {
                throw new IllegalStateException(p + "backoff is \"" + backoff + "\", which isn't a backoff. Use exponential 1s,"
                    + " fixed 30s or none.");
            }
            Integer concurrency = config != null && config.get(p + "concurrency").isPresent() ? number(p + "concurrency", 1, 0) : null;
            return new Settings(attempts, backoff, concurrency, duration(p + "lease", Duration.ofSeconds(30), Duration.ofSeconds(1)),
                duration(p + "poll-interval", Duration.ofSeconds(1), Duration.ofMillis(10)),
                number(p + "keep-completed", 100, 0), number(p + "keep-failed", 1000, 0));
        });
    }

    private String text(String key, String fallback) {
        return config == null ? fallback : config.getString(key, fallback);
    }

    private int number(String key, int fallback, int min) {
        String value = text(key, Integer.toString(fallback)).strip();
        try {
            int n = Integer.parseInt(value);
            if (n >= min) {
                return n;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalStateException(key + " is \"" + value + "\"; use a whole number of at least " + min + ".");
    }

    private Duration duration(String key, Duration fallback, Duration min) {
        String value = text(key, "");
        if (value.isBlank()) {
            return fallback;
        }
        Duration d = Backoff.Durations.parse(value);
        if (d == null || d.compareTo(min) < 0) {
            throw new IllegalStateException(key + " is \"" + value + "\"; use a duration of at least " + min.toMillis()
                + " ms, such as 30s or 500ms.");
        }
        return d;
    }

    /** Builds {@link Queues}. */
    public static final class Builder {
        private QueueStore store;
        private Config config;
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        /** Where jobs are kept. Default: in memory. */
        public Builder store(QueueStore store) {
            this.store = store;
            return this;
        }

        /** Reads {@code marlin.queues.<name>.*} and the shutdown grace. */
        public Builder fromConfig(Config config) {
            this.config = config;
            return this;
        }

        /** The clock for due times; for tests. */
        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Queues build() {
            return new Queues(this);
        }
    }
}
