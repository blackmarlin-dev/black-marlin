---
title: Scheduled jobs
---

# Scheduled jobs

marlin-scheduler runs methods on a schedule: at times written as cron expressions, or at fixed
intervals. There is no proxy or classpath scan: the build finds `@Cron` and `@Every`, checks
them, and writes the code that registers each job.

```bash
marlin add scheduler
```

`marlin add scheduler` adds the dependency and `marlin.scheduler.zone`. If the app has Redis or
Postgres, it also writes `scheduler/SchedulerModule`, which provides a
[lock](#several-instances).

## A job

Put `@Cron` or `@Every` on a public method of a provider:

```java
public class Reports {

    private final ReportStore store;

    public Reports(ReportStore store) {
        this.store = store;
    }

    @Cron("0 0 3 * * *")                    // every day at 03:00
    public void nightly() {
        store.buildDailyReport();
    }

    @Every("5m")                            // every 5 minutes
    public void refreshTotals(JobContext job) {
        store.refreshTotals(job.scheduledAt());
    }
}
```

List the class in a module's `providers`, as with any service. A job method takes no
parameters, or one `JobContext`, which holds the job's name, the time the run was due and
whether it was started by hand. Inject everything else into the constructor.

The build fails with the fix when:

- a schedule is wrong (`the minute 61 is outside 0-59`);
- a zone doesn't exist;
- the method is private, static or takes other parameters;
- the job is on a controller instead of a provider;
- two jobs share a name.

It warns when no module lists the class, because then the jobs never run.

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
`PT90M`. Runs fall on multiples of the interval counted from the Unix epoch. So `@Every("5m")`
runs at :00, :05, :10 and so on, on every instance alike, whenever the app started.

For a time of day, give a whole number of days and `at`:

```java
@Every(value = "7d", at = "18:30", zone = "Africa/Lagos")   // every 7 days at 18:30
public void weeklyDigest() { ... }
```

`at` accepts `10:00`, `10:00:30`, `10am` or `6:30pm`. Days are also counted from the epoch, so
every instance agrees on which days the job runs. To pick the weekday, use `@Cron` instead.

## Several schedules on one job

Stack the annotations. The job runs at each of the schedules:

```java
@Cron("0 0 9 * * TUE")                                  // every Tuesday at 09:00
@Cron("0 30 18 * * SUN")                                // every Sunday at 18:30
@Cron("0 0 23 L * *")                                   // the last day of each month at 23:00
@Every(value = "10d", at = "10:00", zone = "Africa/Lagos")
public void sendDigest(JobContext job) { ... }
```

It's still one job, with one name, one "running" state and one history. When two schedules fall
on the same instant, it runs once. Set `name` on at most one of the annotations.

## Schedules from configuration

Any schedule can come from configuration, with an optional default:

```java
@Cron("${reports.cron:0 0 3 * * *}")
public void nightly() { ... }
```

A value of `-` turns that schedule off, so `reports.cron: "-"` in `application-prod.yml` stops the
job in production. A placeholder without a default that isn't set stops startup and names the key.
So does a cron expression that never matches, such as 30 February.

## How runs behave

- **Virtual threads.** Each run gets its own virtual thread. One timer thread only starts them.
- **No overlap.** While a run is going, the job's next due run on that instance is skipped, and
  the log says so.
- **No catch-up.** Runs missed while the app was down aren't run on startup. The next run is the
  next due time.
- **Failures.** An exception is logged with the job's name and class. The job keeps its schedule.
- **Shutdown.** On shutdown, running jobs get `marlin.server.shutdown-grace` (10 s by default) to
  finish, then they're interrupted.
- **Name.** A job's name is `Class.method` unless `name` sets one.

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

## Tests

Jobs don't run on their schedule in the `test` profile, so they don't fire in the middle of
other tests. Test a job by calling its method:

```java
@MarlinTest(AppModule.class)
class ReportsTest {

    @Test
    void buildsTheDailyReport(Reports reports, ReportStore store) {
        reports.nightly();
        assertEquals(1, store.dailyReports().size());
    }
}
```

To see a job run on its schedule, turn the scheduler on for that test class:
`@MarlinTest(value = AppModule.class, properties = "marlin.scheduler.enabled=true")`.

## In the Dev UI

The Dev UI's **Jobs** section lists every job, with:
- each of its schedules;
- when it runs next;
- its last run: when, how long, how many SQL statements, and the error if it failed;
- how often it has run, failed or been skipped.

**Run now** starts a run straight away; the list refreshes while it's going.
`GET /_marlin/api/jobs` returns the same data as JSON.

## Configuration

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.scheduler.zone` | `UTC` | the zone of schedules that don't name one |
| `marlin.scheduler.enabled` | `false` in the test profile, else `true` | whether jobs run on their schedule |
| `marlin.server.shutdown-grace` | `10s` | how long shutdown waits for running jobs |

## Not yet

A queue for background work, with retries, delays and priorities on Redis, Postgres or memory,
comes next, as its own module. Jobs don't record runs that were missed while the app was down.
