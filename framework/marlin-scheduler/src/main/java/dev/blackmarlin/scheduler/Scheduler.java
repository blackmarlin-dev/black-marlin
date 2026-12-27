package dev.blackmarlin.scheduler;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.locks.Lock;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.query.QueryLog;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the app's {@code @Cron} and {@code @Every} jobs, each run on its own virtual thread.
 *
 * <ul>
 *   <li>A job never overlaps itself on one instance: a run due while the last is still going is
 *       skipped, with a warning. With the app's {@link Locks}, a run holds a lock, so no
 *       instance starts the job again until it finishes.</li>
 *   <li>With a {@link JobLock}, each run happens on one instance only.</li>
 *   <li>Runs missed while the app was down or the machine asleep aren't caught up.</li>
 *   <li>A failed run is logged; the next one happens as planned. For retries, use a queue.</li>
 *   <li>Jobs are off in the {@code test} profile unless {@code marlin.scheduler.enabled} is true;
 *       tests call the methods directly.</li>
 * </ul>
 *
 * On shutdown it stops starting runs and waits up to {@code marlin.server.shutdown-grace} for
 * running ones, then interrupts them.
 */
public final class Scheduler implements Lifecycle, dev.blackmarlin.core.metrics.MetricsSource {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.scheduler");
    /** A run's lock lease; it's renewed while the run goes on. */
    private static final Duration RUN_LEASE = Duration.ofSeconds(30);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");

    private final List<Entry> entries = new ArrayList<>();
    private final JobLock lock;
    private final Locks locks;
    private final boolean enabled;
    private final Duration grace;
    private final Clock clock;
    private final Set<Thread> running = ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService timer;
    private volatile boolean stopped;

    /** One job, with what's known about its runs. */
    private static final class Entry {
        final Job job;
        final Trigger trigger;   // null when turned off with "-"
        final AtomicBoolean busy = new AtomicBoolean();
        final AtomicLong runs = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final AtomicLong skipped = new AtomicLong();
        final AtomicLong elsewhere = new AtomicLong();
        volatile Instant next;
        volatile Map<String, Object> last;

        Entry(Job job, Trigger trigger) {
            this.job = job;
            this.trigger = trigger;
        }
    }

    /**
     * Checks every job's schedule, failing with the job and the fix when one is wrong.
     *
     * @param lock the lock that makes runs happen once across instances, or null
     */
    public Scheduler(Config config, List<Job> jobs, JobLock lock, Clock clock) {
        this(config, jobs, lock, null, clock);
    }

    /**
     * As above, and with the app's locks, so a job's run on one instance stops the others from
     * starting it again until it finishes.
     *
     * @param locks the app's locks, or null
     */
    public Scheduler(Config config, List<Job> jobs, JobLock lock, Locks locks, Clock clock) {
        this.lock = lock;
        this.locks = locks;
        this.clock = clock;
        this.enabled = config.getBoolean("marlin.scheduler.enabled", !config.hasProfile("test"));
        this.grace = config.getDuration("marlin.server.shutdown-grace", Duration.ofSeconds(10));
        ZoneId defaultZone = zone(config.getString("marlin.scheduler.zone", "UTC"), "marlin.scheduler.zone", null);
        for (Job job : jobs) {
            List<Trigger> triggers = new ArrayList<>();
            for (Job.Schedule schedule : job.schedules()) {
                String expression = resolve(config, job, schedule.expression());
                if (!expression.equals("-")) {
                    try {
                        triggers.add(trigger(config, job, schedule, expression, defaultZone, clock));
                    } catch (IllegalStateException e) {
                        String keys = settings(schedule);
                        throw keys.isEmpty() ? e : new IllegalStateException(e.getMessage() + " Its schedule reads " + keys + ".", e);
                    }
                }
            }
            entries.add(new Entry(job, triggers.isEmpty() ? null
                : triggers.size() == 1 ? triggers.getFirst() : new Trigger.AnyTrigger(List.copyOf(triggers))));
        }
    }

    private static Trigger trigger(Config config, Job job, Job.Schedule schedule, String expression, ZoneId defaultZone,
                                   Clock clock) {
        ZoneId zone = schedule.zone().isEmpty() ? defaultZone
            : zone(schedule.zone(), "The zone of " + label(job).replaceFirst("^Job", "job"), null);
        if (schedule.cron()) {
            CronExpression cron;
            try {
                cron = CronExpression.parse(expression);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("The schedule of " + label(job) + " is wrong: " + e.getMessage(), e);
            }
            Trigger trigger = new Trigger.CronTrigger(cron, zone);
            if (trigger.next(clock.instant()).isEmpty()) {
                throw new IllegalStateException(label(job) + " never runs: no date matches \""
                    + expression + "\", such as 30 February. Check the day and month fields.");
            }
            return trigger;
        }
        String where = label(job);
        CalendarSpec.Interval interval;
        try {
            interval = CalendarSpec.interval(expression);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(where + " runs every " + e.getMessage(), e);
        }
        List<String> on = schedule.on().stream().map(v -> resolve(config, job, v)).filter(v -> !v.isEmpty()).toList();
        List<String> atTexts = schedule.at().stream().map(v -> resolve(config, job, v)).filter(v -> !v.isEmpty()).toList();
        String fromText = resolve(config, job, schedule.from());
        if (!interval.wholeDays() && !interval.calendar()) {
            if (!atTexts.isEmpty()) {
                throw new IllegalStateException(where + " runs every " + expression + " at " + String.join(", ", atTexts)
                    + ", but a time of day needs an interval of a day or more, such as 1d, 1w or 1mo.");
            }
            if (!on.isEmpty() || !fromText.isEmpty()) {
                throw new IllegalStateException(where + " runs every " + expression + (on.isEmpty() ? " from " + fromText
                    : " on " + String.join(", ", on)) + ", which needs " + (on.isEmpty() ? "an interval of a day or more"
                    : "an interval in weeks, months or years") + ", such as 1w or 3mo.");
            }
            return new Trigger.EveryTrigger(interval.fixed(), expression);
        }
        if (!interval.calendar() && !on.isEmpty()) {
            throw new IllegalStateException(where + " runs every " + expression + " on " + String.join(", ", on)
                + ", but on needs an interval in weeks, months or years, such as 1w or 3mo. For days, leave on out.");
        }
        if (!interval.calendar() && atTexts.isEmpty() && fromText.isEmpty()) {
            return new Trigger.EveryTrigger(interval.fixed(), expression);
        }
        List<LocalTime> at = new ArrayList<>();
        for (String text : atTexts) {
            LocalTime time = timeOfDay(text).orElseThrow(() -> new IllegalStateException(where + " runs at \"" + text
                + "\", which isn't a time of day. Use 10:00, 22:30, 10am or 6:30pm."));
            if (at.contains(time)) {
                throw new IllegalStateException(where + " lists " + time + " twice in at. Keep one.");
            }
            at.add(time);
        }
        if (at.isEmpty()) {
            at.add(LocalTime.MIDNIGHT);
        }
        LocalDate from = null;
        if (!fromText.isEmpty()) {
            try {
                from = LocalDate.parse(fromText);
            } catch (java.time.format.DateTimeParseException e) {
                throw new IllegalStateException(where + " starts from \"" + fromText + "\", which isn't a date. Write it as"
                    + " 2027-02-01.", e);
            }
        }
        CalendarSpec.Unit unit = interval.calendar() ? interval.unit() : CalendarSpec.Unit.DAYS;
        int count = interval.calendar() ? interval.count() : (int) interval.fixed().toDays();
        List<CalendarSpec.Day> days = new ArrayList<>();
        for (String text : on) {
            try {
                days.add(CalendarSpec.day(unit, text));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(where + ": " + e.getMessage(), e);
            }
        }
        return new Trigger.CalendarTrigger(unit, count, days, at, zone, from);
    }

    /** {@code 10:00}, {@code 10:00:30}, {@code 10am}, {@code 6:30pm}. */
    static Optional<LocalTime> timeOfDay(String text) {
        Matcher m = Pattern.compile("(\\d{1,2})(?::(\\d{2}))?(?::(\\d{2}))?\\s*(am|pm)?").matcher(text.strip().toLowerCase(Locale.ROOT));
        if (!m.matches() || m.group(2) == null && m.group(4) == null) {
            return Optional.empty();
        }
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        int second = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
        if (m.group(4) != null) {
            if (hour < 1 || hour > 12) {
                return Optional.empty();
            }
            hour = hour % 12 + (m.group(4).equals("pm") ? 12 : 0);
        }
        if (hour > 23 || minute > 59 || second > 59) {
            return Optional.empty();
        }
        return Optional.of(LocalTime.of(hour, minute, second));
    }

    /** Whether jobs run here: false in the test profile unless marlin.scheduler.enabled is true. */
    public boolean enabled() {
        return enabled;
    }

    /** The lock in use, or null. */
    public JobLock lock() {
        return lock;
    }

    /** The locks that stop runs overlapping across instances, or null. */
    public Locks locks() {
        return locks;
    }

    @Override
    public synchronized void onStart() {
        if (!enabled) {
            LOG.log(System.Logger.Level.INFO, "Scheduled jobs are off" + (entries.isEmpty() ? "." : " (" + entries.size()
                + "): set marlin.scheduler.enabled: true to run them here."));
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "marlin-scheduler");
            t.setDaemon(true);
            return t;
        });
        Instant now = clock.instant();
        int on = 0;
        for (Entry entry : entries) {
            if (entry.trigger != null) {
                plan(entry, now);
                on++;
            }
        }
        if (on > 0) {
            LOG.log(System.Logger.Level.INFO, "Scheduled " + on + (on == 1 ? " job" : " jobs")
                + (lock == null ? "; each instance runs them (provide a JobLock to run each once across instances)" : "")
                + (locks == null ? "." : (lock == null ? ", and" : ";") + " a run holds a lock, so jobs don't overlap across instances."));
        }
    }

    @Override
    public void onStop() {
        stopped = true;
        ScheduledExecutorService stopping;
        synchronized (this) {
            stopping = timer;
            if (timer != null) {
                timer.shutdownNow();
            }
        }
        long deadline = System.nanoTime() + grace.toNanos();
        // A tick already firing may still start a run; wait for it, so the runs below are all of them.
        if (stopping != null) {
            try {
                stopping.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (Thread thread : List.copyOf(running)) {
            try {
                long left = deadline - System.nanoTime();
                if (left > 0) {
                    thread.join(Duration.ofNanos(left));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (Thread thread : List.copyOf(running)) {
            LOG.log(System.Logger.Level.WARNING, "Job " + thread.getName().substring(4) + " was still running after "
                + grace.toSeconds() + "s of shutdown; interrupting it. Raise marlin.server.shutdown-grace to give jobs longer.");
            thread.interrupt();
        }
    }

    /** The trigger of a job, or null when it's off; for tests. */
    Trigger trigger(String name) {
        return entries.stream().filter(e -> e.job.name().equals(name)).findFirst().map(e -> e.trigger).orElse(null);
    }

    /**
     * Starts a run of {@code name} now, on this instance, without the lock.
     *
     * @return empty when there's no such job, else whether a run started (false while one is running)
     */
    public Optional<Boolean> runNow(String name) {
        for (Entry entry : entries) {
            if (entry.job.name().equals(name)) {
                return Optional.of(execute(entry, clock.instant(), true));
            }
        }
        return Optional.empty();
    }

    @Override
    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        for (Entry e : entries) {
            String job = e.job.name();
            metrics.counter("scheduler.runs", "Scheduled job runs, failed ones included", e.runs::get, "job", job);
            metrics.counter("scheduler.failures", "Runs that threw, or whose lock couldn't be claimed", e.failures::get, "job", job);
            metrics.counter("scheduler.skipped", "Runs not started because the last one hadn't finished", e.skipped::get, "job", job);
            metrics.counter("scheduler.elsewhere", "Runs another instance claimed", e.elsewhere::get, "job", job);
        }
    }

    /** The next {@code n} runs after {@code after}, so a schedule can be checked by eye. */
    static List<String> upcoming(Trigger trigger, Instant after, int n) {
        List<String> out = new ArrayList<>();
        Instant at = after;
        for (int i = 0; i < n; i++) {
            Optional<Instant> next = trigger.next(at);
            if (next.isEmpty()) {
                break;
            }
            at = next.get();
            out.add(at.toString());
        }
        return out;
    }

    /** Every job, its schedule and its last run, for the Dev UI. */
    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : entries) {
            Map<String, Object> job = new LinkedHashMap<>();
            job.put("name", e.job.name());
            job.put("source", e.job.source());
            job.put("schedule", e.trigger == null ? "off" : e.trigger.describe());
            job.put("schedules", e.trigger == null ? List.of()
                : e.trigger instanceof Trigger.AnyTrigger any ? any.triggers().stream().map(Trigger::describe).toList()
                : List.of(e.trigger.describe()));
            job.put("next", enabled && e.trigger != null && e.next != null ? e.next.toString() : null);
            job.put("upcoming", e.trigger == null ? List.of() : upcoming(e.trigger, clock.instant(), 3));
            job.put("running", e.busy.get());
            job.put("runs", e.runs.get());
            job.put("failures", e.failures.get());
            job.put("skipped", e.skipped.get());
            job.put("elsewhere", e.elsewhere.get());
            job.put("last", e.last);
            out.add(job);
        }
        return out;
    }

    // ---------------------------------------------------------------- running

    private void plan(Entry entry, Instant after) {
        Optional<Instant> next = entry.trigger.next(after);
        if (next.isEmpty() || stopped) {
            entry.next = null;
            return;
        }
        Instant tick = next.get();
        entry.next = tick;
        long delay = Math.max(0, Duration.between(clock.instant(), tick).toMillis());
        synchronized (this) {
            if (!timer.isShutdown()) {
                timer.schedule(() -> fire(entry, tick), delay, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void fire(Entry entry, Instant tick) {
        if (stopped) {
            return;
        }
        Instant now = clock.instant();
        // From the later of the tick and now, so a machine that slept doesn't replay missed runs.
        plan(entry, now.isAfter(tick) ? now : tick);
        execute(entry, tick, false);
    }

    private boolean execute(Entry entry, Instant tick, boolean manual) {
        Job job = entry.job;
        if (!entry.busy.compareAndSet(false, true)) {
            if (!manual) {
                entry.skipped.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "Job " + job.name() + " was still running when its next run was due at " + tick
                    + "; skipped that run. Make it faster, or run it less often.");
            }
            return false;
        }
        if (!manual && lock != null) {
            boolean claimed;
            try {
                claimed = lock.claim(job.name(), tick, hold(entry, tick));
            } catch (RuntimeException e) {
                entry.busy.set(false);
                entry.failures.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "Couldn't claim the run of job " + job.name() + " due at " + tick + ", so it"
                    + " didn't run: " + e.getMessage() + ". Check the " + lock.getClass().getSimpleName() + "'s connection.");
                return false;
            }
            if (!claimed) {
                entry.busy.set(false);
                entry.elsewhere.incrementAndGet();
                return false;
            }
        }
        Lock held = null;
        if (!manual && locks != null) {
            try {
                held = locks.tryAcquire(lockName(job), RUN_LEASE).orElse(null);
            } catch (RuntimeException e) {
                entry.busy.set(false);
                entry.failures.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "Couldn't take the lock of job " + job.name() + " for its run due at " + tick
                    + ", so it didn't run: " + e.getMessage() + ". Check the " + locks.store().getClass().getSimpleName()
                    + "'s connection.");
                return false;
            }
            if (held == null) {
                entry.busy.set(false);
                entry.skipped.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "Job " + job.name() + " is still running on another instance, so its run due at "
                    + tick + " was skipped. Make it faster, or run it less often.");
                return false;
            }
        }
        Lock runLock = held;
        if (stopped && !manual) {
            // The app began stopping while this run was claimed: don't start it.
            if (runLock != null) {
                runLock.close();
            }
            entry.busy.set(false);
            return false;
        }
        Thread run = Thread.ofVirtual().name("job-" + job.name()).unstarted(() -> {
            Instant started = clock.instant();
            long began = System.nanoTime();
            Throwable[] failure = new Throwable[1];
            try {
                QueryLog log = QueryLog.capture(() -> {
                    try {
                        job.task().run(new JobContext(job.name(), tick, manual));
                    } catch (Throwable e) {
                        failure[0] = e;
                    }
                });
                record(entry, tick, started, System.nanoTime() - began, failure[0], log.count(), manual);
            } finally {
                if (runLock != null) {
                    runLock.close();
                }
                entry.busy.set(false);
                // Last, so onStop, which waits for the runs in this set, returns after the lock is released.
                running.remove(Thread.currentThread());
            }
        });
        // Tracked before it starts, so onStop waits for it even when it stops in between.
        running.add(run);
        run.start();
        return true;
    }

    /** The lock a job's runs hold: its name, or a hash of a name too long for a lock. */
    static String lockName(Job job) {
        String name = "marlin.job:" + job.name();
        return name.length() <= 200 ? name : "marlin.job:" + Integer.toHexString(job.name().hashCode()) + ":"
            + job.name().substring(0, 150);
    }

    private void record(Entry entry, Instant tick, Instant started, long nanos, Throwable failure, int statements, boolean manual) {
        entry.runs.incrementAndGet();
        Map<String, Object> last = new LinkedHashMap<>();
        last.put("scheduledAt", tick.toString());
        last.put("startedAt", started.toString());
        last.put("ms", Math.round(nanos / 10_000.0) / 100.0);
        last.put("ok", failure == null);
        last.put("error", failure == null ? null : failure.toString());
        last.put("statements", statements);
        last.put("manual", manual);
        entry.last = last;
        if (failure != null) {
            entry.failures.incrementAndGet();
            LOG.log(System.Logger.Level.ERROR, label(entry.job) + " failed; it runs again as"
                + " scheduled.", failure);
        } else if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
            LOG.log(System.Logger.Level.DEBUG, "Job " + entry.job.name() + " ran in " + last.get("ms") + " ms");
        }
    }

    /** How long a claim lasts: until the run after this one, between a second and a day. */
    private static Duration hold(Entry entry, Instant tick) {
        Duration until = entry.trigger.next(tick).map(n -> Duration.between(tick, n)).orElse(Duration.ofDays(1));
        return until.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1)
            : until.compareTo(Duration.ofDays(1)) > 0 ? Duration.ofDays(1) : until;
    }

    // ---------------------------------------------------------------- settings

    private static String resolve(Config config, Job job, String expression) {
        Matcher m = PLACEHOLDER.matcher(expression);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String key = m.group(1).strip();
            Optional<String> value = config.get(key);
            if (value.isEmpty() && m.group(2) == null) {
                throw new IllegalStateException(label(job) + " reads its schedule from " + key
                    + ", which isn't set. Set it in application.yml, or give a default: ${" + key + ":0 0 3 * * *}.");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value.orElse(m.group(2)).strip()));
        }
        m.appendTail(out);
        return out.toString().strip();
    }


    /** "Job Reports.build", with where it's declared when its name doesn't say. */
    static String label(Job job) {
        String declared = job.source().replace('#', '.');
        boolean said = declared.equals(job.name());
        return "Job " + job.name() + (said ? "" : " (" + job.source() + ")");
    }

    /** The settings a schedule reads through ${...}, such as "reports.at", or empty. */
    private static String settings(Job.Schedule schedule) {
        List<String> keys = new ArrayList<>();
        List<String> parts = new ArrayList<>(List.of(schedule.expression(), schedule.from()));
        parts.addAll(schedule.on());
        parts.addAll(schedule.at());
        for (String part : parts) {
            Matcher m = PLACEHOLDER.matcher(part);
            while (m.find()) {
                if (!keys.contains(m.group(1).strip())) {
                    keys.add(m.group(1).strip());
                }
            }
        }
        return keys.size() < 2 ? String.join("", keys)
            : String.join(", ", keys.subList(0, keys.size() - 1)) + " and " + keys.getLast();
    }

    private static ZoneId zone(String id, String what, Job job) {
        try {
            return ZoneId.of(id.equalsIgnoreCase("UTC") ? "UTC" : id);
        } catch (DateTimeException e) {
            String city = "/" + id.strip().replace(' ', '_').toLowerCase(Locale.ROOT);
            String fix = ZoneId.getAvailableZoneIds().stream()
                .filter(z -> z.toLowerCase(Locale.ROOT).endsWith(city))
                .sorted()
                .findFirst()
                .map(z -> " Write " + z + ".")
                .orElse(" Use a region such as Europe/Paris or America/New_York, or UTC.");
            throw new IllegalStateException(what + (job == null ? "" : " (" + job.source() + ")") + " is \"" + id + "\", which isn't"
                + " a time zone." + fix, e);
        }
    }
}
