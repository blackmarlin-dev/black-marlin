# 0019. Scheduler: checked annotations, generated registration, optional locks

**Status:** accepted; built · **Date:** 2026-12-18

## Context
Apps need recurring work: nightly reports, cleanups, digests, syncs. Spring has `@Scheduled`,
NestJS has `@nestjs/schedule`, and Quarkus has `@Scheduled`. Each finds jobs at run time, and a
wrong cron expression shows up only when the app starts. Several instances then run every job,
unless a library such as ShedLock is added.

Black Marlin wires apps at compile time, without scanning or proxies. Its requests already run on
virtual threads. The roadmap puts a queue (retries, delays, priorities) after the scheduler.

Developers want to say "every Tuesday at 9, every Sunday at 18:30 and the last day of the month".
Annotation values must be compile-time constants, so chained calls such as
`@Every(10d).at(10am).and(...)` can't be written in Java annotations.

## Decision
- **A new module, `marlin-scheduler`.** Its `Feature` starts a `Scheduler` when the app has jobs.
- **`@Cron` and `@Every` on public methods of providers.**
  - The processor checks each schedule at build time: cron fields, ranges, names and macros;
    interval syntax and minimum; zones; time of day. It also checks method shape and unique job
    names.
  - It writes one registration per job in the module's wiring:
    `Jobs.of(c).job(name, task, source).cron(...).every(...)`.
- **Several schedules = several annotations.**
  - Both annotations are `@Repeatable`, and stacking them runs the job at each schedule. It
    stays one job, with one name and one state.
  - `@Every` takes `at` (with whole-day intervals) and `zone`, for "every 10 days at 10:00" in a
    given zone.
  - The chain the developer asked for appears in the generated code, not in the annotation
    syntax.
- **Cron** is six fields with seconds, or five, with names, `?`, `L` for the last day of the month,
  and macros. Clock changes behave like a wall clock.
- **Intervals** are aligned to the Unix epoch, so instances agree on when runs are due.
- **Runs.**
  - Each run has its own virtual thread, started by one timer thread.
  - No overlap per instance; runs that come due mid-run are skipped and logged.
  - No catch-up after downtime.
  - Shutdown waits `marlin.server.shutdown-grace`, then interrupts.
  - Each run gets a `QueryLog`, so the Dev UI shows its statement count.
- **Locks are optional and per run.**
  - `JobLock.claim(job, dueTime, hold)`, with `RedisJobLock` (`SET NX` with expiry) and
    `DatabaseJobLock` (an insert into `marlin_job_runs` that does nothing on conflict).
  - An instance that can't reach the lock skips the run.
  - Without a lock, the log says each instance runs every job.
- **Off in the test profile** unless `marlin.scheduler.enabled` is set.
- **Schedules can come from configuration** (`${key:default}`); `-` turns a schedule off.
- **Dev UI.**
  - A Jobs section shows schedules, next run, last run, counts and a Run now button.
  - The run endpoint requires an `X-Marlin-Dev` header, so another site's page can't start
    jobs.
- **`marlin add scheduler`** adds the module and writes `SchedulerModule` with the right lock:
  Redis if the app has it, else Postgres with its migration.

## Consequences
- A schedule that can't work fails the build or startup, with the job and the fix.
- The scheduler holds no job state on disk. A queue with retries, delays, priorities and a failed
  list is the next module, on Redis, Postgres (`SKIP LOCKED`) or memory. A workflow engine such as
  Temporal stays optional and later.
- Locks are per due time, not leader election: a slow instance can't take over another's run.
  A run that is still going when the next one comes due on another instance can overlap it.
  Long jobs should take their own lock, or move to the queue.
