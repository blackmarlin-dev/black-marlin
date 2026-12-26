---
title: Background jobs and queues
---

# Background jobs and queues

marlin-queue runs work outside the request: sending email, rendering invoices, calling slow
services. A service adds a job to a named queue, and a `@Worker` method runs it, on this instance
or another.

Jobs that fail are retried with a growing wait between attempts. Jobs can be delayed,
prioritised and deduplicated. They're kept in Postgres, in Redis, or in memory.

```bash
marlin add queue
```

`marlin add queue` adds the dependency and writes `queue/QueueModule`. It provides `Queues` with a
store, chosen in this order:

- **Redis**, if the app has it;
- **Postgres**, if it has that, along with the `marlin_queue_jobs` migration;
- **memory**, otherwise.

## Adding jobs

Get a typed `Queue` from `Queues`, usually in a constructor, and add jobs to it:

```java
public class Signups {

    public record WelcomeEmail(String to, String name) {
    }

    private final Queue<WelcomeEmail> emails;

    public Signups(Queues queues) {
        this.emails = queues.of("emails", WelcomeEmail.class);
    }

    public void signUp(User user) {
        emails.add(new WelcomeEmail(user.email(), user.name()));
    }
}
```

Import `QueueModule` in the module of a service that adds jobs. A payload is stored as JSON, so
use a record or another type JSON reads back. A queue carries one payload type, and asking for it
with another type fails at startup.

Options go between `job(...)` and `add()`:

```java
emails.job(new WelcomeEmail(user.email(), user.name()))
    .id("welcome:" + user.id())          // added once while a job with this id exists
    .delay(Duration.ofMinutes(10))       // or .at(instant)
    .priority(10)                        // -100 to 100, higher runs first
    .attempts(5)                         // default 3
    .backoff("exponential 2s")           // or "fixed 30s", "none"
    .add();
```

`add()` returns the job's id. With `id(...)`, adding the same id again does nothing while that
job is still in the queue: waiting, running, completed or failed. Use it to queue a piece of work
once, such as one welcome email per user.

## Workers

```java
public class Mailer {

    private static final Logger log = LoggerFactory.getLogger(Mailer.class);

    private final SmtpClient smtp;   // your own mail client

    public Mailer(SmtpClient smtp) {
        this.smtp = smtp;
    }

    @Worker("emails")
    public void send(WelcomeEmail email) {
        smtp.send(email.to(), "Welcome, " + email.name());
    }

    @Worker(value = "invoices", concurrency = 4)
    public void render(InvoiceRequest request, QueueJob job) {
        log.info("Rendering {} (attempt {} of {})", request.number(), job.attempt(), job.maxAttempts());
        ...
    }
}
```

A worker is a public method of a provider. It takes the payload, and optionally the `QueueJob`,
which holds the job's id, its attempt number and when it was added. List the class in a module's
`providers`.

- **Concurrency.** `concurrency` sets how many jobs of the queue one instance runs at once, each
  on its own virtual thread. `marlin.queues.<name>.concurrency` overrides it. 0 runs none on that
  instance, for an instance that only adds jobs.
- **Build checks.** The build fails, naming the fix, when:
  - the method is private or static;
  - it takes something other than a payload and a `QueueJob`;
  - the payload has type arguments (`List<Email>`), so wrap it in a record;
  - the queue name isn't valid;
  - a queue has two workers;
  - the worker is on a controller.

A library can also bring its own worker in code, with
`queues.worker(name, Type.class, (payload, job) -> ..., source, concurrency)`.
[marlin-mail](mail.md) works on the `mail` queue this way.

## Retries and failures

A worker that throws fails that attempt. The job waits for its backoff, then runs again:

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

When running the job again can't succeed, such as an email to a mailbox that doesn't exist, throw
`PermanentFailure`. The job fails at once, without its remaining attempts:

```java
Customer customer = customers.find(invoice.customerId())
    .orElseThrow(() -> new PermanentFailure("Customer " + invoice.customerId() + " was deleted."));
```

Your own exceptions can say the same once, for every job and Kafka consumer. Put
`@NotRetryable` on the class, and a job that throws it, or a subclass of it, fails at once:

```java
@NotRetryable
public class MailboxGone extends RuntimeException { ... }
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

## Tests

Workers run in tests. With the in-memory store, a test adds a job and waits for the queues to
empty:

```java
@MarlinTest(AppModule.class)
class SignupsTest {

    @Test
    void sendsTheWelcomeEmail(Signups signups, Queues queues, FakeSmtp smtp) throws Exception {
        signups.signUp(new User("ada@example.com", "Ada"));
        assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(1, smtp.sent().size());
    }
}
```

`awaitIdle` waits until no job is waiting or running. Jobs delayed to later, retries waiting for
their backoff included, don't count. To test the add without running the job, set
`marlin.queues.<name>.concurrency: 0` and read `queues.counts(name)`.

## In the Dev UI

The Dev UI's **Queues** section lists each queue with its worker and how many jobs are waiting,
delayed, running, completed and failed. Pick a count to see those jobs, with their payload,
attempts and error. Failed jobs have **Retry** and **Remove**. The list refreshes while jobs are
waiting or running.

## Coming from BullMQ

| BullMQ | Black Marlin |
| --- | --- |
| `queue.add(name, data, opts)` | `queue.job(payload)....add()` |
| `jobId` | `.id(...)` |
| `delay` | `.delay(...)` or `.at(...)` |
| `priority` (1 runs first) | `.priority(...)`, from -100 to 100, higher runs first |
| `attempts`, `backoff` | `.attempts(...)`, `.backoff(...)`, or per queue in config |
| `removeOnComplete` / `removeOnFail` | `keep-completed` / `keep-failed` |
| `new Worker(name, fn, { concurrency })` | `@Worker(value = name, concurrency = n)` |
| repeatable jobs | `@Cron` adding a job (see above) |
| Redis only | Redis, Postgres or memory |

Not yet: flows (parent and child jobs), rate limits per queue, job progress events, and pausing
a queue.
