---
title: Scheduled jobs (cron)
---

# Scheduled jobs (cron)

marlin-scheduler runs methods on a schedule: at fixed intervals, on the calendar ("every three
months on the last day at 18:00"), or at times written as cron expressions. It's the Black
Marlin counterpart of Spring's `@Scheduled` and NestJS's `@Cron`. There is no proxy or classpath
scan: the build finds `@Cron` and `@Every`, checks them, and writes the code that registers each
job.

## Quick start

```bash
marlin add scheduler
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Created src/main/resources/db/migration/V9__marlin_scheduler.sql
Created src/main/java/com/example/shelf/scheduler/SchedulerModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

It adds the dependency and `marlin.scheduler.zone`. If the app has Redis or Postgres, it also
writes `scheduler/SchedulerModule`, which provides a [lock](#several-instances), so each run
happens on one instance. Run `marlin db sync` afterwards, as it asks.

## A job

The shelf app from [First steps](../introduction/first-steps/index.md) rebuilds a CSV report
of every bookmark each night. Put `@Cron` or `@Every` on a public method of a provider:

```java
package com.example.shelf.bookmarks.service;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.scheduler.Every;
import dev.blackmarlin.scheduler.JobContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Rebuilds reports/bookmarks.csv nightly; admins can also POST /bookmarks/report. */
@Injectable
public class NightlyReport {

    private static final Logger log = LoggerFactory.getLogger(NightlyReport.class);

    private final BookmarksReport report;

    public NightlyReport(BookmarksReport report) {
        this.report = report;
    }

    @Every(value = "1d", at = "${shelf.report.at:03:00}")
    public void rebuild(JobContext run) {
        if (!report.rebuildIfFree()) {
            log.info("Skipped the {} run: an admin is rebuilding it", run.scheduledAt());
        }
    }
}
```

List the class in a module's `providers`, as with any service. A job method takes no
parameters, or one `JobContext`, which holds the job's name, the time the run was due and
whether it was started by hand. Inject everything else into the constructor.

The time comes from `shelf.report.at`, 03:00 unless it's set (see
[Schedules from configuration](#schedules-from-configuration)). The job calls
`BookmarksReport.rebuildIfFree()`, which holds a [lock](locks.md) while it writes, because an
admin can also start the same rebuild with `POST /bookmarks/report`.

At startup the log says how many jobs there are:

```text
INFO  marlin.scheduler  Scheduled 1 job; a run holds a lock, so jobs don't overlap across
  instances.
```

## Cron expressions

`@Cron` takes six fields: second, minute, hour, day of month, month and day of week. A five-field
expression starts at the minute, with the second set to 0.

| Expression | Runs |
| --- | --- |
| `0 0 3 * * *` | every day at 03:00 |
| `0 30 8 * * MON-FRI` | weekdays at 08:30 |
| `0 0 9 * * TUE` | Tuesdays at 09:00 |
| `0 0 23 L * *` | the last day of every month at 23:00 |
| `0 0 8 1 * *` | the 1st of every month at 08:00 |
| `0 */15 * * * *` | every 15 minutes, on the quarter hour |
| `0 0 0 1 1 *` | 1 January at midnight |

- Fields take lists (`MON,WED`), ranges (`9-17`) and steps (`*/10`, `9-17/2`).
- Months take names (`JAN`), and days of the week take names (`MON`), with Sunday as 0 or 7.
- `?` means "any" in the two day fields.
- `L` in the day of month means its last day.
- When both day fields are set, a day that matches either one runs the job, as in classic cron.
- The macros are `@hourly`, `@daily` (or `@midnight`), `@weekly`, `@monthly` and `@yearly`.

Times are in `marlin.scheduler.zone`, which defaults to UTC. A job can name its own zone:
`@Cron(value = "0 0 9 * * *", zone = "Europe/Paris")`. Clock changes behave like a wall clock:
- a time skipped in spring runs as late as the gap is long, so 02:30 runs at 03:30;
- a time repeated in autumn runs once.

## Intervals

`@Every` takes an interval: `500ms`, `30s`, `5m`, `2h`, `1d`, or an ISO-8601 duration such as
`PT90M`. Words work too: `"90 seconds"`, `"2 hours"`. Runs fall on multiples of the interval
counted from the Unix epoch. So `@Every("5m")` runs at :00, :05, :10 and so on, on every
instance alike, whenever the app started.

For a time of day, give a whole number of days and `at`. `at` takes several times:

```java
// twice a day
@Every(value = "1d", at = {"09:00", "18:30"}, zone = "Africa/Lagos")
public void digest() { ... }
```

`at` accepts `10:00`, `10:00:30`, `10am` or `6:30pm`. Days are counted from the epoch in the zone,
so every instance agrees on which days a `10d` job runs.

## Weeks, months and years

`@Every` also counts weeks (`w`), months (`mo`) and years (`y`), or `"2 weeks"`, `"3 months"`,
`"1 year"`. `on` says which days:

```java
@Every(value = "1w", on = {"MON", "THU"}, at = "09:00")    // Mondays and Thursdays
@Every(value = "1mo", on = "15", at = "08:00")             // the 15th of each month
@Every(value = "1mo", on = "last", at = "23:00")           // the last day of the month
@Every(value = "1mo", on = "first MON", at = "10:00")      // the first Monday
@Every(value = "3 months", on = "last FRI", at = "18:00")  // quarterly, last Friday
@Every(value = "1y", on = "MAR 15")                        // every 15 March at 00:00
```

| With | `on` takes | Without `on` |
| --- | --- | --- |
| weeks | `MON` to `SUN` (or `MONDAY`) | Monday |
| months | `1` to `31`, `last`, `first MON` … `fourth MON`, `last FRI` | the 1st |
| years | `MAR 15` or `15 MAR` | 1 January |

A day the month doesn't have runs on the month's last day: `on = "31"` runs on 30 April and on 28
or 29 February, and a yearly `FEB 29` runs on 28 February in other years. Without `at`, calendar
schedules run at 00:00 in the zone. For "just before midnight", write the time: `at = "23:59"`.

Every instance agrees on which weeks, months and years a job runs without talking to the others.
Weeks are counted from Monday 29 December 1969, months from January 1970 and years from 1970, all
in the zone. So `3mo` runs in January, April, July and October, `6mo` in January and July, and
`2w` in alternate weeks. To start the cycle somewhere else, give `from`:

```java
// every other Monday, from 11 January
@Every(value = "2w", on = "MON", at = "09:00", from = "2027-01-11")
// February, May, August, November
@Every(value = "3mo", from = "2027-02-01")
```

Nothing runs before `from`.

`1M` fails the build, because it could mean a minute or a month: write `1m` or `1mo`. So do an
`on` that doesn't fit the unit, a time listed twice, and `on` or `from` with an interval shorter
than they allow.

### Common intervals by name

`Repeat` holds the common intervals as strings, so they combine with `on`, `at` and `zone`:

```java
@Every(Repeat.HOURLY)
@Every(value = Repeat.DAILY, at = "06:00")
@Every(value = Repeat.WEEKLY, on = "MON", at = "09:00")
@Every(value = Repeat.MONTHLY, on = "last", at = "18:00")
@Every(value = Repeat.QUARTERLY, on = "first MON", at = "10:00", zone = "Africa/Lagos")
@Every(value = Repeat.YEARLY, on = "MAR 15")
```

`EVERY_MINUTE`, `HOURLY`, `DAILY`, `WEEKLY`, `FORTNIGHTLY`, `MONTHLY`, `QUARTERLY`,
`TWICE_A_YEAR` and `YEARLY`.

### The same schedule both ways

| Schedule | `@Every` | `@Cron` |
| --- | --- | --- |
| Every day at 06:00 | `@Every(value = "1d", at = "06:00")` | `@Cron("0 0 6 * * *")` |
| Weekdays at 09:00 | `@Every(value = "1w", on = {"MON", "TUE", "WED", "THU", "FRI"}, at = "09:00")` | `@Cron("0 0 9 * * MON-FRI")` |
| The 1st of each month | `@Every(Repeat.MONTHLY)` | `@Cron("0 0 0 1 * *")` |
| The last day of each month at 23:00 | `@Every(value = "1mo", on = "last", at = "23:00")` | `@Cron("0 0 23 L * *")` |
| Quarterly on the last day at 18:00 | `@Every(value = "3mo", on = "last", at = "18:00")` | `@Cron("0 0 18 L 1,4,7,10 *")` |
| The last Friday of each month | `@Every(value = "1mo", on = "last FRI")` | none |
| Every other Monday | `@Every(value = "2w", on = "MON")` | none |
| Every 15 March | `@Every(value = "1y", on = "MAR 15")` | `@Cron("0 0 0 15 3 *")` |

Cron stays the better fit for patterns within a day, such as every 15 minutes during office hours:
`@Cron("0 */15 8-17 * * MON-FRI")`.

## Several schedules on one job

Stack the annotations. The job runs at each of the schedules:

```java
@Cron("0 0 9 * * TUE")         // every Tuesday at 09:00
@Cron("0 30 18 * * SUN")       // every Sunday at 18:30
@Cron("0 0 23 L * *")          // the last day of each month at 23:00
@Every(value = "10d", at = "10:00", zone = "Africa/Lagos")
public void sendDigest(JobContext job) { ... }
```

It's still one job, with one name, one "running" state and one history. When two schedules fall
on the same instant, it runs once. Set `name` on at most one of the annotations.

## Schedules from configuration

Any schedule can come from configuration, with an optional default. That includes `on`, `at`
and `from`:

```java
@Cron("${reports.cron:0 0 3 * * *}")
public void nightly() { ... }

@Every(value = "${billing.every:1mo}", on = "${billing.on:last}",
    at = "${billing.at:18:00}")
public void invoice() { ... }
```

Values from configuration are checked when the app starts, with the same messages as the build,
plus the setting they came from (see [When it fails](#when-it-fails)).

A value of `-` turns that schedule off, so `reports.cron: "-"` in `application-prod.yml` stops the
job in production. A placeholder without a default that isn't set stops startup and names the key.
So does a cron expression that never matches, such as 30 February.

## How runs behave

- **Virtual threads.** Each run gets its own virtual thread. One timer thread only starts them.
- **No overlap.** While a run is going, the job's next due run on that instance is skipped, and
  the log says so. With [locks](locks.md) in the app, this holds across instances too (see
  below).
- **No catch-up.** Runs missed while the app was down aren't run on startup. The next run is the
  next due time.
- **Failures.** An exception is logged with the job's name and class. The job keeps its schedule.
- **Shutdown.** On shutdown, running jobs get `marlin.server.shutdown-grace` (10 s by default) to
  finish, then they're interrupted.
- **Name.** A job's name is `Class.method` unless `name` sets one.

A run that throws is logged, and the job runs again at its next time:

```text
ERROR  marlin.scheduler  Job NightlyReport.rebuild failed; it runs again as scheduled.
       IllegalStateException: Storage is full
         at com.example.shelf.bookmarks.service.NightlyReport.rebuild(...java:24)
         … 8 more frames (MARLIN_LOG_FRAMES=all shows them)
```

## Several instances

Without a lock, each instance of the app runs every job. That's fine for work that's safe to
repeat, such as refreshing a cache. For anything else, provide a `JobLock`. The first instance to
claim a run does it, and the others skip it.

| Lock | Provide | Claims |
| --- | --- | --- |
| `RedisJobLock` | `new RedisJobLock(redis)` | a key per job and due time, which expires on its own |
| `DatabaseJobLock` | `new DatabaseJobLock(db)` | a row in `marlin_job_runs`, through a migration `marlin add scheduler` writes |

`marlin add scheduler` writes the lock for you. It picks `RedisJobLock` when the app has Redis
and `DatabaseJobLock` when it has Postgres. With neither, it tells you that each instance runs
every job; run it again after `marlin add redis` or `marlin add postgres`. `DatabaseJobLock`
deletes rows older than a week.

If an instance can't reach the lock, it skips that run instead of risking it twice. The lock
applies to scheduled runs only. **Run now** in the Dev UI always runs the job on the instance you
asked.

### Slow jobs on several instances

A `JobLock` makes each run happen once, but it doesn't stop two runs overlapping. If a run on one
instance is still going when the next one is due, another instance can claim that next run and
start it alongside.

To stop that, run `marlin add locks`. When the app has `Locks`, each scheduled run also holds a
lock named `marlin.job:<job name>` until it finishes. A run that comes due while another instance
holds the lock is skipped, and the log says so. The lock lasts 30 seconds and is renewed while the
run goes on, so an instance that crashes mid-run frees it within 30 seconds.

There's nothing to configure: a job never runs twice at once, on one instance or across several.
For work that should stay running on one instance, rather than run on a schedule, use a
[`@Leader` method](locks.md#a-leader-on-one-instance).

## Testing

Jobs don't run on their schedule in the `test` profile, so they don't fire in the middle of
other tests. Test a job by calling its method:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.service.NightlyReport;
import dev.blackmarlin.scheduler.JobContext;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class NightlyReportTest {

    @Test
    void theNightlyRunWritesTheReport(TestClient client, NightlyReport job,
                                      Storage storage) {
        var kai = signedIn(client, "kai@mail.test");
        var jeps = Map.of("url", "https://openjdk.org/jeps", "title", "JEPs");
        kai.post("/bookmarks", jeps);

        job.rebuild(new JobContext("NightlyReport.rebuild", Instant.now(), true));

        byte[] report = storage.bytes("reports/bookmarks.csv");
        String csv = new String(report, StandardCharsets.UTF_8);
        assertTrue(csv.contains(",https://openjdk.org/jeps\n"), csv);
    }
}
```

To see a job run on its schedule, turn the scheduler on for that test class:
`@MarlinTest(value = AppModule.class, properties = "marlin.scheduler.enabled=true")`.

## In the Dev UI

The Dev UI's **Jobs** section lists every job, with:
- each of its schedules, in words ("every 3 months on the last day at 18:00 (Africa/Lagos)");
- its next three runs, in your browser's time, to check a schedule by eye;
- when it runs next;
- its last run: when, how long, how many SQL statements, and the error if it failed;
- how often it has run, failed or been skipped.

**Run now** starts a run straight away; the list refreshes while it's going.
`GET /_marlin/api/jobs` returns the same data as JSON:

```json
{
    "enabled": true,
    "lock": "DatabaseJobLock",
    "overlapLock": "DatabaseLocks",
    "jobs": [
        {
            "name": "NightlyReport.rebuild",
            "source": "NightlyReport#rebuild",
            "schedule": "every day at 03:00 (UTC)",
            "next": "2026-12-28T03:00:00Z",
            "upcoming": [
                "2026-12-28T03:00:00Z",
                "2026-12-29T03:00:00Z",
                "2026-12-30T03:00:00Z"
            ],
            "running": false,
            "runs": 0,
            "failures": 0,
            "skipped": 0,
            "elsewhere": 0,
            "last": null
        }
    ]
}
```

## Configuration

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.scheduler.zone` | `UTC` | the zone of schedules that don't name one |
| `marlin.scheduler.enabled` | `false` in the test profile, else `true` | whether jobs run on their schedule |
| `marlin.server.shutdown-grace` | `10s` | how long shutdown waits for running jobs |

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `@EnableScheduling` | `ScheduleModule.forRoot()` | `marlin add scheduler` |
| `@Scheduled(cron = "0 0 3 * * *")` | `@Cron('0 0 3 * * *')` | `@Cron("0 0 3 * * *")` |
| `@Scheduled(fixedRate = 300000)` | `@Interval(300000)` | `@Every("5m")`, on the clock |
| `@Scheduled(cron = "${reports.cron}")` | `@Cron(process.env.REPORTS_CRON)` | `@Cron("${reports.cron:0 0 3 * * *}")`, `-` turns it off |
| `zone = "Europe/Paris"` | `timeZone: 'Europe/Paris'` | `zone = "Europe/Paris"`, or `marlin.scheduler.zone` |
| ShedLock | A lock you write | `JobLock`, written by `marlin add scheduler` |
| A wrong cron fails at startup | A wrong cron fails at startup | A wrong schedule fails the build |

Calendar schedules such as "the last Friday of each month" or "every other Monday" have no cron
form; `@Every` writes them directly.

## When it fails

The build checks every schedule and names the fix.

**A time of day that doesn't exist**, such as `at = "25:00"`:

```text
error: @Every on NightlyReport.rebuild: "25:00" isn't a time of day. Use 10:00, 22:30,
  10am or 6:30pm.
```

**`1M`**, which could be either unit:

```text
error: @Every on NightlyReport.rebuild: "1M" could mean minutes or months. Write 1m for
  minutes or 1mo for months.
```

**Days of the week on a daily job**, such as `@Every(value = "1d", on = "MON")`:

```text
error: @Every on NightlyReport.rebuild: on = "MON" needs an interval in weeks, months or
  years, such as 1w or 3mo. For days, leave on out.
```

**A cron field out of range**, such as `@Cron("0 61 3 * * *")`:

```text
error: @Cron on NightlyReport.rebuild: the minute 61 is outside 0-59.
```

**A day the month never has**, such as `@Every(value = "1y", on = "FEB 30")`:

```text
error: @Every on NightlyReport.rebuild: on = "FEB 30": February has no day 30.
```

**A city where a zone goes**:

```text
error: @Every on NightlyReport.rebuild: zone "Lagos" isn't a time zone: write
  Africa/Lagos.
```

**Parameters other than `JobContext`**:

```text
error: NightlyReport.rebuild is a scheduled job, so it takes no parameters, or one
  JobContext. Inject what it needs into NightlyReport's constructor.
```

**A class no module lists** is a warning, because its jobs never run:

```text
warning: NightlyReport has scheduled jobs but no @Module lists it in providers, so they
  never run. Add it to a module's providers.
```

The build also fails for a private or static method, a job on a controller, and two jobs with
one name.

**A wrong value from configuration**, such as `shelf.report.at: "3 in the morning"`, stops the
app as it starts, and names the setting:

```text
IllegalStateException: Job NightlyReport.rebuild runs at "3 in the morning", which isn't a
  time of day. Use 10:00, 22:30, 10am or 6:30pm. Its schedule reads shelf.report.at.
```

## Related pages

- [Queues](queues.md): a job that adds work to a queue, for retries and delays
- [Locks](locks.md): `tryRun`, and a `@Leader` method that stays running on one instance
- [Metrics and operations](ops.md): `scheduler.runs`, `failures`, `skipped` and `elsewhere`
- [Configuration](../overview/configuration.md): profiles, and where `shelf.report.at` can be set
