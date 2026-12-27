package dev.blackmarlin.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.locks.MemoryLocks;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SchedulerTest {

    private final List<Scheduler> started = new ArrayList<>();

    @AfterEach
    void stop() {
        started.forEach(Scheduler::onStop);
    }

    private static Config config(String... args) {
        return Config.load(Path.of("build", "no-config"), args, Map.of(), SchedulerTest.class.getClassLoader());
    }

    private Scheduler start(Config config, JobLock lock, Job... jobs) {
        Scheduler scheduler = new Scheduler(config, List.of(jobs), lock, Clock.systemUTC());
        scheduler.onStart();
        started.add(scheduler);
        return scheduler;
    }

    private static Job every(String name, String interval, Job.Task task) {
        return new Job(name, List.of(Job.Schedule.every(interval, "", "")), task, "Test#" + name);
    }

    private static Job cron(String name, String expression, String zone) {
        return new Job(name, List.of(Job.Schedule.cron(expression, zone)), job -> { }, "Reports#" + name);
    }

    @Test
    void anEveryJobRunsAtItsInterval() throws Exception {
        CountDownLatch three = new CountDownLatch(3);
        List<Instant> ticks = new CopyOnWriteArrayList<>();
        start(config(), null, every("tick", "50ms", job -> {
            ticks.add(job.scheduledAt());
            three.countDown();
        }));

        assertTrue(three.await(5, TimeUnit.SECONDS));
        assertTrue(ticks.stream().allMatch(t -> t.toEpochMilli() % 50 == 0), "runs fall on multiples of the interval: " + ticks);
    }

    @Test
    void jobsAreOffInTheTestProfile() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Scheduler scheduler = start(config("--profile=test"), null, every("tick", "20ms", job -> runs.incrementAndGet()));

        Thread.sleep(150);

        assertFalse(scheduler.enabled());
        assertEquals(0, runs.get());
        assertTrue(scheduler.runNow("tick").orElseThrow(), "they can still be started by hand");
    }

    @Test
    void aLockMakesEachRunHappenOnce() throws Exception {
        Set<String> claimed = ConcurrentHashMap.newKeySet();
        JobLock shared = (job, tick, hold) -> claimed.add(job + "@" + tick);
        List<Instant> runs = new CopyOnWriteArrayList<>();
        Job.Task task = job -> runs.add(job.scheduledAt());
        Scheduler a = start(config(), shared, every("tick", "50ms", task));
        Scheduler b = start(config(), shared, every("tick", "50ms", task));

        Thread.sleep(400);

        // One snapshot: both schedulers keep running while the assertions read it.
        List<Instant> seen = List.copyOf(runs);
        assertTrue(seen.size() >= 3, seen.toString());
        assertEquals(seen.size(), Set.copyOf(seen).size(), "no tick ran twice: " + seen);
        long elsewhere = ((Number) a.status().getFirst().get("elsewhere")).longValue()
            + ((Number) b.status().getFirst().get("elsewhere")).longValue();
        assertTrue(elsewhere >= 2, "the other instance saw the runs claimed");
    }

    @Test
    void aSlowJobDoesntOverlapItself() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Scheduler scheduler = start(config(), null, every("slow", "20ms", job -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(120);
            running.decrementAndGet();
        }));

        Thread.sleep(400);

        assertEquals(1, most.get());
        assertTrue(((Number) scheduler.status().getFirst().get("skipped")).longValue() > 0);
    }

    @Test
    void withLocksASlowJobDoesntOverlapAcrossInstances() throws Exception {
        Set<String> claimed = ConcurrentHashMap.newKeySet();
        JobLock shared = (job, tick, hold) -> claimed.add(job + "@" + tick);
        MemoryLocks store = new MemoryLocks();
        Locks locksA = Locks.of(store);
        Locks locksB = Locks.of(store);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        AtomicInteger runs = new AtomicInteger();
        Job.Task slow = job -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            runs.incrementAndGet();
            Thread.sleep(150);
            running.decrementAndGet();
        };
        // Each instance claims every other tick, so without the run lock B would start while A's run goes on.
        Scheduler a = new Scheduler(config(), List.of(every("slow", "30ms", slow)), shared, locksA, Clock.systemUTC());
        Scheduler b = new Scheduler(config(), List.of(every("slow", "30ms", slow)), shared, locksB, Clock.systemUTC());
        started.add(a);
        started.add(b);
        a.onStart();
        b.onStart();

        Thread.sleep(600);
        a.onStop();
        b.onStop();

        assertTrue(runs.get() >= 2, "it ran: " + runs.get());
        assertEquals(1, most.get(), "never two runs at once, on either instance");
        long skipped = ((Number) a.status().getFirst().get("skipped")).longValue()
            + ((Number) b.status().getFirst().get("skipped")).longValue();
        assertTrue(skipped > 0, "runs due while the other instance ran were skipped");
        assertTrue(store.holder(Scheduler.lockName(every("slow", "30ms", slow))).isEmpty(), "the run lock is released");
        locksA.onStop();
        locksB.onStop();
    }

    @Test
    void aFailedRunIsRecordedAndTheNextOneHappens() throws Exception {
        CountDownLatch twice = new CountDownLatch(2);
        Scheduler scheduler = start(config(), null, every("flaky", "30ms", job -> {
            twice.countDown();
            throw new IllegalStateException("boom");
        }));

        assertTrue(twice.await(5, TimeUnit.SECONDS));
        Thread.sleep(20);
        Map<String, Object> job = scheduler.status().getFirst();
        assertTrue(((Number) job.get("failures")).longValue() >= 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> last = (Map<String, Object>) job.get("last");
        assertEquals(false, last.get("ok"));
        assertEquals("java.lang.IllegalStateException: boom", last.get("error"));
    }

    @Test
    void schedulesComeFromConfig() {
        Scheduler scheduler = new Scheduler(config("--reports.cron=0 0 6 * * *", "--sync.every=-"),
            List.of(cron("build", "${reports.cron}", "Europe/Paris"),
                every("sync", "${sync.every}", job -> { }),
                every("defaulted", "${missing.key:15m}", job -> { })),
            null, Clock.systemUTC());
        List<Map<String, Object>> status = scheduler.status();
        assertEquals("0 0 6 * * * (Europe/Paris)", status.get(0).get("schedule"));
        assertEquals("off", status.get(1).get("schedule"));
        assertEquals("every 15m", status.get(2).get("schedule"));
    }

    @Test
    void scheduleMistakesStopStartupNamingTheJob() {
        var missing = assertThrows(IllegalStateException.class, () -> new Scheduler(config(),
            List.of(cron("build", "${reports.cron}", "")), null, Clock.systemUTC()));
        assertTrue(missing.getMessage().contains("Job build (Reports#build) reads its schedule from reports.cron, which isn't set"),
            missing.getMessage());

        var never = assertThrows(IllegalStateException.class, () -> new Scheduler(config(),
            List.of(cron("leap", "0 0 0 30 2 *", "")), null, Clock.systemUTC()));
        assertTrue(never.getMessage().contains("never runs"), never.getMessage());

        var zone = assertThrows(IllegalStateException.class, () -> new Scheduler(config("--marlin.scheduler.zone=Mars/Olympus"),
            List.of(), null, Clock.systemUTC()));
        assertTrue(zone.getMessage().contains("marlin.scheduler.zone is \"Mars/Olympus\", which isn't a time zone"), zone.getMessage());
        var city = assertThrows(IllegalStateException.class, () -> new Scheduler(config("--marlin.scheduler.zone=Lagos"),
            List.of(), null, Clock.systemUTC()));
        assertEquals("marlin.scheduler.zone is \"Lagos\", which isn't a time zone. Write Africa/Lagos.", city.getMessage());
    }

    @Test
    void stackedSchedulesRunAtEachOfThem() {
        // Every Tuesday at 09:00, every Sunday at 18:30, and the last day of each month at 23:00.
        Job digest = new Job("digest", List.of(Job.Schedule.cron("0 0 9 * * TUE", ""), Job.Schedule.cron("0 30 18 * * SUN", ""),
            Job.Schedule.cron("0 0 23 L * *", "")), job -> { }, "Digest#send");
        Clock friday = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);
        Scheduler scheduler = new Scheduler(config(), List.of(digest), null, friday);

        assertEquals("0 0 9 * * TUE (UTC) and 0 30 18 * * SUN (UTC) and 0 0 23 L * * (UTC)",
            scheduler.status().getFirst().get("schedule"));
        List<Instant> runs = new ArrayList<>();
        Trigger trigger = scheduler.trigger("digest");
        Instant t = friday.instant();
        for (int i = 0; i < 6; i++) {
            t = trigger.next(t).orElseThrow();
            runs.add(t);
        }
        assertEquals(List.of(Instant.parse("2026-12-20T18:30:00Z"), Instant.parse("2026-12-22T09:00:00Z"),
            Instant.parse("2026-12-27T18:30:00Z"), Instant.parse("2026-12-29T09:00:00Z"),
            Instant.parse("2026-12-31T23:00:00Z"), Instant.parse("2027-01-03T18:30:00Z")), runs);
    }

    @Test
    void schedulesThatMeetRunOnce() {
        Job job = new Job("twice", List.of(Job.Schedule.cron("0 0 9 * * *", ""), Job.Schedule.every("1d", "09:00", "")),
            j -> { }, "T#twice");
        Scheduler scheduler = new Scheduler(config(), List.of(job), null, Clock.systemUTC());
        Trigger trigger = scheduler.trigger("twice");
        Instant first = trigger.next(Instant.parse("2026-12-18T12:00:00Z")).orElseThrow();
        assertEquals(Instant.parse("2026-12-19T09:00:00Z"), first);
        assertEquals(Instant.parse("2026-12-20T09:00:00Z"), trigger.next(first).orElseThrow());
    }

    @Test
    void everyFewDaysAtATimeOfDay() {
        Job job = new Job("backup", List.of(Job.Schedule.every("10d", "10am", "Europe/Paris")), j -> { }, "Backups#run");
        Scheduler scheduler = new Scheduler(config(), List.of(job), null, Clock.systemUTC());
        Trigger trigger = scheduler.trigger("backup");
        assertEquals("every 10 days at 10:00 (Europe/Paris)", trigger.describe());

        Instant first = trigger.next(Instant.parse("2026-12-18T12:00:00Z")).orElseThrow();
        Instant second = trigger.next(first).orElseThrow();
        ZonedDateTime a = first.atZone(ZoneId.of("Europe/Paris"));
        ZonedDateTime b = second.atZone(ZoneId.of("Europe/Paris"));
        assertEquals(LocalTime.of(10, 0), a.toLocalTime());
        assertEquals(0, Math.floorMod(a.toLocalDate().toEpochDay(), 10), "days line up the same way on every instance");
        assertEquals(a.toLocalDate().plusDays(10), b.toLocalDate());

        // Across the March clock change it stays at 10:00 local time.
        Instant march = trigger.next(Instant.parse("2027-03-20T00:00:00Z")).orElseThrow();
        Instant after = trigger.next(march).orElseThrow();
        assertEquals(LocalTime.of(10, 0), march.atZone(ZoneId.of("Europe/Paris")).toLocalTime());
        assertEquals(LocalTime.of(10, 0), after.atZone(ZoneId.of("Europe/Paris")).toLocalTime());
    }

    @Test
    void timesOfDay() {
        assertEquals(LocalTime.of(10, 0), Scheduler.timeOfDay("10:00").orElseThrow());
        assertEquals(LocalTime.of(10, 0, 30), Scheduler.timeOfDay("10:00:30").orElseThrow());
        assertEquals(LocalTime.of(10, 0), Scheduler.timeOfDay("10am").orElseThrow());
        assertEquals(LocalTime.of(18, 30), Scheduler.timeOfDay("6:30 PM").orElseThrow());
        assertEquals(LocalTime.of(0, 0), Scheduler.timeOfDay("12am").orElseThrow());
        assertEquals(LocalTime.of(12, 0), Scheduler.timeOfDay("12pm").orElseThrow());
        for (String wrong : List.of("10", "25:00", "13pm", "noon", "10:60")) {
            assertTrue(Scheduler.timeOfDay(wrong).isEmpty(), wrong);
        }
    }

    @Test
    void aTimeOfDayNeedsWholeDays() {
        var e = assertThrows(IllegalStateException.class, () -> new Scheduler(config(),
            List.of(new Job("sync", List.of(Job.Schedule.every("6h", "10:00", "")), j -> { }, "Sync#run")), null, Clock.systemUTC()));
        assertTrue(e.getMessage().contains("runs every 6h at 10:00, but a time of day needs an interval of a day or more"), e.getMessage());

        var time = assertThrows(IllegalStateException.class, () -> new Scheduler(config(),
            List.of(new Job("sync", List.of(Job.Schedule.every("1d", "noon", "")), j -> { }, "Sync#run")), null, Clock.systemUTC()));
        assertTrue(time.getMessage().contains("runs at \"noon\", which isn't a time of day"), time.getMessage());
    }

    @Test
    void aWrongScheduleFromConfigurationNamesItsSetting() {
        var e = assertThrows(IllegalStateException.class, () -> new Scheduler(config("--reports.at=3 in the morning"),
            List.of(new Job("Reports.nightly", List.of(Job.Schedule.every("1d", "${reports.at:03:00}", "")), j -> { },
                "Reports#nightly")), null, Clock.systemUTC()));
        assertEquals("Job Reports.nightly runs at \"3 in the morning\", which isn't a time of day. Use 10:00, 22:30, 10am or"
            + " 6:30pm. Its schedule reads reports.at.", e.getMessage());
    }

    @Test
    void shutdownWaitsForARunningJob() throws Exception {
        CountDownLatch began = new CountDownLatch(1);
        AtomicInteger finished = new AtomicInteger();
        Scheduler scheduler = start(config("--profile=test"), null, every("report", "1h", job -> {
            began.countDown();
            Thread.sleep(200);
            finished.incrementAndGet();
        }));
        scheduler.runNow("report");
        assertTrue(began.await(5, TimeUnit.SECONDS));

        scheduler.onStop();

        assertEquals(1, finished.get(), "the run finished before onStop returned");
    }

    @Test
    void shutdownInterruptsAJobThatOutlivesTheGrace() throws Exception {
        CountDownLatch began = new CountDownLatch(1);
        AtomicInteger interrupted = new AtomicInteger();
        Scheduler scheduler = start(config("--profile=test", "--marlin.server.shutdown-grace=100ms"), null, every("stuck", "1h", job -> {
            began.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.incrementAndGet();
            }
        }));
        scheduler.runNow("stuck");
        assertTrue(began.await(5, TimeUnit.SECONDS));

        long t0 = System.nanoTime();
        scheduler.onStop();

        assertTrue(Duration.ofNanos(System.nanoTime() - t0).toMillis() < 2000);
        Thread.sleep(50);
        assertEquals(1, interrupted.get());
    }

    @Test
    void runNowTellsUnknownAndBusyJobsApart() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Scheduler scheduler = start(config("--profile=test"), null, every("report", "1h", job -> release.await()));

        assertTrue(scheduler.runNow("nope").isEmpty());
        assertTrue(scheduler.runNow("report").orElseThrow());
        assertFalse(scheduler.runNow("report").orElseThrow(), "it's still running");
        release.countDown();
    }
}
