---
title: Background jobs and queues
---

# Background jobs and queues

marlin-queue runs work outside the request: imports, emails, invoices, calls to slow services. A
service adds a job to a named queue, and a `@Worker` method runs it, on this instance or another.
It does what BullMQ does for NestJS, or Sidekiq for Rails.

Jobs that fail are retried with a growing wait between attempts. Jobs can be delayed,
prioritised and deduplicated. They're kept in Postgres, in Redis, or in memory.

## Quick start

```bash
marlin add queue
```

```text
Updated build.gradle.kts
Created src/main/resources/db/migration/V6__marlin_queue.sql
Created src/main/java/com/example/shelf/queue/QueueModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

Then run `marlin db sync`, as it asks, to add the new table to `db/schema.json`.

`queue/QueueModule` provides `Queues` with a store, chosen in this order:

- **Redis**, if the app has it;
- **Postgres**, if it has that, along with the `marlin_queue_jobs` migration;
- **memory**, otherwise.

In the module, trimmed of its comment:

```java
@Module(imports = DatabaseModule.class, exports = Queues.class)
public final class QueueModule {

    @Provides
    static Queues queues(Config config, Db db) {
        return Queues.builder().fromConfig(config)
            .store(new DatabaseQueueStore(db)).build();
    }
}
```

## Adding jobs and running them

The shelf app from [First steps](../introduction/first-steps/index.md) imports up to 500
bookmarks at a time. In the background, the request doesn't wait for the rows:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.QueueJob;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.queue.Worker;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Imports run in the background, so a list of 500 bookmarks doesn't hold the request. */
@Injectable
public class BookmarkImportJobs {

    public record ImportJob(String ownerId, List<CreateBookmarkRequest> rows) {
    }

    private static final Logger log = LoggerFactory.getLogger(BookmarkImportJobs.class);

    private final Queue<ImportJob> jobs;
    private final BookmarkImports imports;

    public BookmarkImportJobs(Queues queues, BookmarkImports imports) {
        this.jobs = queues.of("imports", ImportJob.class);
        this.imports = imports;
    }

    /** Returns the job's id. */
    public String queue(String ownerId, List<CreateBookmarkRequest> rows) {
        return jobs.add(new ImportJob(ownerId, rows));
    }

    @Worker(value = "imports", concurrency = 2)
    public void run(ImportJob job, QueueJob info) {
        log.info("Importing {} bookmarks (attempt {} of {})",
            job.rows().size(), info.attempt(), info.maxAttempts());
        imports.importAll(job.ownerId(), job.rows());
    }
}
```

Get a typed `Queue` from `Queues` in the constructor, and add jobs to it. The route answers 202
with the job's id:

```java
    @Post("/imports")
    @Status(202)
    public Map<String, String> queueImport(@CurrentUser Principal caller,
                                           @Body ImportRequest request) {
        return Map.of("job", importJobs.queue(caller.subject(), request.bookmarks()));
    }
```

```bash
curl -X POST http://localhost:6275/bookmarks/imports -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"bookmarks":[{"url":"https://openjdk.org","title":"OpenJDK"}]}'
```

```text
{"job":"7568b8d2-dbd1-47a3-98c0-940ab0bae558"}
```

```text
POST  /bookmarks/imports  202  12 ms
INFO  bookmarks.service.BookmarkImportJobs  Importing 2 bookmarks (attempt 1 of 3)
INFO  bookmarks.service.BookmarksService    Saved bookmark 01a2b566-...  host=openjdk.org
```

- **The module.** Import `QueueModule` in the module of a service that adds jobs, and list the
  class with the `@Worker` in its `providers`.
- **The payload** is stored as JSON, so use a record or another type JSON reads back. A queue
  carries one payload type.
- **The worker** is a public method of a provider. It takes the payload, and optionally the
  `QueueJob`: the job's id, its attempt number and when it was added.
- **Concurrency.** `concurrency` sets how many jobs of the queue one instance runs at once, each
  on its own virtual thread. `marlin.queues.<name>.concurrency` overrides it. 0 runs none on that
  instance, for an instance that only adds jobs.

The worker calls `BookmarkImports`, which holds a [lock](locks.md) for the account, so two
imports for one account don't run at once, even on two instances.

A library can also bring its own worker in code, with
`queues.worker(name, Type.class, (payload, job) -> ..., source, concurrency)`.
[marlin-mail](mail.md) works on the `mail` queue this way.

### Job options

Options go between `job(...)` and `add()`:

```java
jobs.job(new ImportJob(ownerId, rows))
    .id("import:" + uploadId)            // added once while a job with this id exists
    .delay(Duration.ofMinutes(10))       // or .at(instant)
    .priority(10)                        // -100 to 100, higher runs first
    .attempts(5)                         // default 3
    .backoff("exponential 2s")           // or "fixed 30s", "none"
    .add();
```

`add()` returns the job's id. With `id(...)`, adding the same id again does nothing while that
job is still in the queue: waiting, running, completed or failed. Use it to queue a piece of work
once, such as one import per uploaded file.

## Retries and failures

A worker that throws fails that attempt. The job waits for its backoff, then runs again:

```text
WARN   marlin.queue  Job 9ecbfbfc-... of queue imports failed (attempt 1 of 3); it runs
       again in 1094 ms: java.lang.IllegalStateException: The import service is down
WARN   marlin.queue  Job 9ecbfbfc-... of queue imports failed (attempt 2 of 3); it runs
       again in 2147 ms: java.lang.IllegalStateException: The import service is down
ERROR  marlin.queue  Job 9ecbfbfc-... of queue imports failed on its last attempt (3 of
       3). It stays in the failed list until it's retried or removed.
       IllegalStateException: The import service is down
         at com.example.shelf.bookmarks.service.BookmarkImportJobs.run(...java:39)
         … 5 more frames (MARLIN_LOG_FRAMES=all shows them)
```

| Backoff | Waits |
| --- | --- |
| `exponential 1s` (default) | 1 s, 2 s, 4 s, … up to an hour, plus up to 10% at random |
| `fixed 30s` | 30 s each time |
| `none` | runs again straight away |

After its last attempt, the job is failed. It stays in the failed list with its error and the
first lines of its stack, until it's retried or removed:
- **In the Dev UI**, with Retry and Remove.
- **In code**, with `queues.retry(name, id)` and `queues.remove(name, id)`. A retried job starts
  its attempts again.

When running the job again can't succeed, such as an import for an account that was deleted,
throw `PermanentFailure`. The job fails at once, without its remaining attempts:

```java
throw new PermanentFailure("Account " + job.ownerId() + " was deleted.");
```

```text
ERROR  marlin.queue  Job 7bc4feef-... of queue imports failed for good on attempt 1,
       without retries: Account 5eb4ef51-... was deleted. It stays in the failed list
       until it's retried or removed.
```

Your own exceptions can say the same once, for every job and Kafka consumer. Put
`@NotRetryable` on the class, and a job that throws it, or a subclass of it, fails at once:

```java
@NotRetryable
public class AccountGone extends RuntimeException { ... }
```

`@ErrorStatus(value = 404, retry = false)` says it too, for an exception that also answers over
HTTP.

A payload that no longer reads as the worker's type, after a field was renamed for example, fails
at once without retries. It stays in the failed list until you fix the type and retry it.

## Where jobs are kept

| Store | Use it for | In a transaction |
| --- | --- | --- |
| `DatabaseQueueStore(db)` | apps on Postgres | the job is part of the transaction: queued only if it commits |
| `RedisQueueStore(redis)` | many jobs, many instances | the job is added after the commit, never if it rolls back |
| `InMemoryQueueStore` (default) | development, tests | the job is added after the commit, never if it rolls back |

**Postgres.**
- The job is written with the rest of the transaction, so an order and its "send receipt" job
  commit together or not at all.
- Workers claim jobs with `FOR UPDATE SKIP LOCKED`, so instances don't wait on each other.

**Redis.**
- A job added inside a transaction waits for the commit.
- If the app stops between the commit and the add, that job is lost. When a job must never be
  lost, keep it in Postgres.
- Each operation is one Lua script.
- A queue's keys share a hash slot, so it works on Redis Cluster.

**Memory.**
- Jobs are gone when the app stops, and each instance has its own.
- With jobs in memory under the `prod` profile, a warning is logged at startup.

**Traces.** A job keeps the [trace](tracing.md) it was added in, in every store, so its worker
continues it, even hours later. A job added outside a request or another job starts a trace of
its own when it runs.

## Several instances

Any number of instances can work on a queue. An instance that claims a job holds a lease on it,
30 seconds by default (`marlin.queues.<name>.lease`), and extends the lease while the job runs.
If the instance stops, the lease runs out and the job goes back to waiting:
- the attempt counts;
- with no attempts left, the job is failed.

A job runs at least once. If an instance stops after the work is done but before the job is
marked complete, another instance runs it again. Make workers safe to repeat: check whether the
email was already sent, or use an idempotency key with the service you call.

On shutdown, an instance stops taking jobs and waits for running ones, up to
`marlin.server.shutdown-grace` (10 s by default). It then interrupts the rest and puts them back
in the queue.

## Repeating jobs

Use a [scheduled job](scheduler.md) that adds to the queue. An id per run keeps the job from being
added twice when several instances run the schedule:

```java
@Injectable
public class NightlyReports {

    private final Queue<NightlyReport> reports;

    public NightlyReports(Queues queues) {
        this.reports = queues.of("reports", NightlyReport.class);
    }

    @Cron("0 0 2 * * *")
    public void nightly(JobContext run) {
        reports.job(new NightlyReport()).id("nightly:" + run.scheduledAt()).add();
    }
}
```

## Settings

Per queue, under `marlin.queues.<name>`:

| Key | Default | What it does |
| --- | --- | --- |
| `attempts` | `3` | runs before a job fails for good, unless the job sets its own |
| `backoff` | `exponential 1s` | the wait between attempts, unless the job sets its own |
| `concurrency` | the `@Worker`'s, else 1 | jobs one instance runs at once; 0 for none |
| `lease` | `30s` | how long a claimed job is held without a heartbeat |
| `poll-interval` | `1s` | how often idle workers look for jobs added by other instances or now due |
| `keep-completed` | `100` | completed jobs kept, newest first |
| `keep-failed` | `1000` | failed jobs kept, newest first |

A job added on the same instance as its worker starts at once. Jobs added on another instance,
or whose delay just ended, start within `poll-interval`.

## Testing

Workers run in tests, against the store the app uses. A test adds a job and waits for the queues
to empty:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkImportJobsTest {

    @Test
    void anImportRunsInTheBackground(TestClient client, Queues queues) throws Exception {
        var joy = signedIn(client, "joy@mail.test");
        var rows = List.of(
            Map.of("url", "https://openjdk.org", "title", "OpenJDK"),
            Map.of("url", "https://jte.gg", "title", "jte"));

        var queued = joy.post("/bookmarks/imports", Map.of("bookmarks", rows));
        assertEquals(202, queued.status());

        assertTrue(queues.awaitIdle(Duration.ofSeconds(10)));
        assertEquals(2, joy.get("/bookmarks").json(Bookmark[].class).length);
    }
}
```

`awaitIdle` waits until no job is waiting or running. Jobs delayed to later, retries waiting for
their backoff included, don't count. To test the add without running the job, set
`marlin.queues.<name>.concurrency: 0` in `application-test.yml` and read `queues.counts(name)`.

## In the Dev UI

The Dev UI's **Queues** section lists each queue with its worker and how many jobs are waiting,
delayed, running, completed and failed. Pick a count to see those jobs, with their payload,
attempts and error. Failed jobs have **Retry** and **Remove**. The list refreshes while jobs are
waiting or running.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS (BullMQ) | Black Marlin |
| --- | --- | --- |
| JobRunr, or `@Async` with no retries | `@nestjs/bullmq` | `marlin add queue` and `Queues` |
| `BackgroundJob.enqueue(...)` | `queue.add(name, data, opts)` | `queue.job(payload)....add()` |
| | `jobId` | `.id(...)` |
| `BackgroundJob.schedule(...)` | `delay` | `.delay(...)` or `.at(...)` |
| | `priority` (1 runs first) | `.priority(...)`, from -100 to 100, higher runs first |
| `@Job(retries = 5)` | `attempts`, `backoff` | `.attempts(...)`, `.backoff(...)`, or per queue in config |
| | `removeOnComplete` / `removeOnFail` | `keep-completed` / `keep-failed` |
| A job's method | `@Processor(name)` with `process()` | `@Worker(value = name, concurrency = n)` |
| Recurring jobs | Repeatable jobs | `@Cron` adding a job (see above) |
| A database or Redis | Redis only | Postgres, Redis or memory |

Not yet: flows (parent and child jobs), rate limits per queue, job progress events, and pausing
a queue.

## When it fails

The build checks each `@Worker`, and fails naming the fix.

**A private or static method:**

```text
error: @Worker method BookmarkImportJobs.run must be public and not static: workers call
  it on the provider Black Marlin creates.
```

**Something other than the payload and a `QueueJob`**, such as `run(ImportJob job, String
ownerId)`:

```text
error: BookmarkImportJobs.run is a @Worker, so it takes the job's payload, and
  optionally a QueueJob: run(ImportJob job) or run(ImportJob job, QueueJob queued).
```

**A payload with type arguments**, such as `rows(List<CreateBookmarkRequest> rows)`:

```text
error: BookmarkImportJobs.rows takes a List<CreateBookmarkRequest> payload. Payloads are
  read back from JSON by their class, so use a class without type arguments, such as a
  record: record RowsJob(...) wrapping it.
```

**Two workers for one queue:**

```text
error: Queue imports has two workers: BookmarkImportJobs.again and BookmarkImportJobs.run.
  A queue has one worker method; give the other its own queue.
```

**A queue name with spaces**, such as `@Worker("Bookmark imports")`:

```text
error: @Worker on BookmarkImportJobs.run: "Bookmark imports" isn't a queue name. Use
  letters, digits, '.', '_' and '-', such as emails or billing.invoices.
```

**A `marlin_queue_jobs` table made before jobs kept their trace** still runs jobs, each in a
new trace, and logs once:

```text
marlin_queue_jobs has no trace column, so each job's worker starts a new trace
  instead of continuing the one that added the job. Run `marlin add queue` to
  write the migration that adds it, or add one with: alter table
  marlin_queue_jobs add column trace text;
```

Run `marlin add queue` again. It keeps `queue/QueueModule.java` and writes
`V<n>__marlin_queue_trace.sql`, which adds the column.

**One queue asked for with two payload types** stops the app as it starts:

```text
IllegalArgumentException: Queue imports carries ImportJob (Queues.of("imports",
  ImportJob.class)), not String (Queues.of("imports", String.class)). A queue has one
  payload type; use another queue.
```

## Related pages

- [Scheduled jobs](scheduler.md): `@Cron` and `@Every`, and a queue for the heavy part
- [Locks](locks.md): one import per account, across instances
- [Mail](mail.md): `mailer.queue(...)` sends through the `mail` queue
- [Metrics and operations](ops.md): `queue.jobs` and `queue.job.runs`
