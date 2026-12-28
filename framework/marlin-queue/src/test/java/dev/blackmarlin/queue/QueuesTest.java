package dev.blackmarlin.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.queue.QueueStore.State;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class QueuesTest {

    record Email(String to) {
    }

    record Invoice(long number) {
    }

    private final List<Queues> started = new ArrayList<>();

    @AfterEach
    void stop() {
        started.forEach(Queues::onStop);
    }

    private static Config config(String... args) {
        return Config.load(Path.of("build/no-config"), args, Map.of(), QueuesTest.class.getClassLoader());
    }

    private Queues start(Config config, Workers.Definition<?>... workers) {
        Queues queues = Queues.builder().fromConfig(config).build();
        queues.attach(List.of(workers), null);
        queues.onStart();
        started.add(queues);
        return queues;
    }

    private static <T> Workers.Definition<T> worker(String queue, Class<T> type, Workers.Handler<T> handler) {
        return new Workers.Definition<>(queue, type, handler, "Test#" + queue, 1);
    }

    @Test
    void aWorkerRunsEachJob() throws Exception {
        List<String> sent = new CopyOnWriteArrayList<>();
        Queues queues = start(config(), worker("emails", Email.class, (email, job) -> sent.add(email.to())));
        Queue<Email> emails = queues.of("emails", Email.class);

        emails.add(new Email("ada@example.com"));
        emails.add(new Email("grace@example.com"));

        assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(List.of("ada@example.com", "grace@example.com"), sent);
        assertEquals(2L, emails.counts().get(State.COMPLETED));
    }

    @Test
    void aWorkerContinuesTheTraceTheJobWasAddedIn() throws Exception {
        List<dev.blackmarlin.core.tracing.TraceContext> seen = new CopyOnWriteArrayList<>();
        Queues queues = start(config(), worker("emails", Email.class,
            (email, job) -> seen.add(dev.blackmarlin.core.tracing.TraceContext.current().orElseThrow())));
        dev.blackmarlin.core.tracing.TraceContext trace = dev.blackmarlin.core.tracing.TraceContext.continued(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", "vendor=x").orElseThrow();
        dev.blackmarlin.core.tracing.TraceContext.runIn(trace, () -> queues.of("emails", Email.class).add(new Email("ada@example.com")));
        queues.of("emails", Email.class).add(new Email("grace@example.com"));

        assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(trace.traceId(), seen.get(0).traceId());
        assertEquals(trace.spanId(), seen.get(0).parentId(), "a new span under the one that added the job");
        assertEquals("vendor=x", seen.get(0).traceState());
        assertFalse(trace.traceId().equals(seen.get(1).traceId()), "a job added outside a trace starts one");
    }

    @Test
    void tracingOffLeavesJobsOutOfTraces() throws Exception {
        List<Boolean> traced = new CopyOnWriteArrayList<>();
        Queues queues = start(config("--marlin.tracing.enabled=false"), worker("emails", Email.class,
            (email, job) -> traced.add(dev.blackmarlin.core.tracing.TraceContext.current().isPresent())));
        dev.blackmarlin.core.tracing.TraceContext.runIn(dev.blackmarlin.core.tracing.TraceContext.start(),
            () -> queues.of("emails", Email.class).add(new Email("ada@example.com")));

        assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(List.of(false), traced);
    }

    @Test
    void aFailedAttemptRunsAgainAfterItsBackoff() throws Exception {
        List<Integer> attempts = new CopyOnWriteArrayList<>();
        Queues queues = start(config("--marlin.queues.emails.backoff=fixed 20ms"), worker("emails", Email.class, (email, job) -> {
            attempts.add(job.attempt());
            if (job.attempt() < 3) {
                throw new java.io.IOException("SMTP timeout");
            }
        }));
        queues.of("emails", Email.class).add(new Email("ada@example.com"));

        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queues.counts("emails").get(State.COMPLETED) == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertEquals(List.of(1, 2, 3), attempts);
        assertEquals(1L, queues.counts("emails").get(State.COMPLETED));
    }

    @Test
    void aJobOutOfAttemptsIsFailedUntilRetried() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Queues queues = start(config(), worker("emails", Email.class, (email, job) -> {
            if (runs.incrementAndGet() <= 2) {
                throw new IllegalStateException("mailbox full");
            }
        }));
        String id = queues.of("emails", Email.class).job(new Email("ada@example.com")).attempts(2).backoff("none").add();

        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queues.counts("emails").get(State.FAILED) == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        QueueStore.View failed = queues.jobs("emails", State.FAILED, 10).getFirst();
        assertEquals(id, failed.id());
        assertTrue(failed.error().startsWith("java.lang.IllegalStateException: mailbox full\n\tat "), failed.error());

        assertTrue(queues.retry("emails", id));
        assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(3, runs.get());
        assertEquals(1L, queues.counts("emails").get(State.COMPLETED));
    }

    @Test
    void aPayloadThatDoesNotReadFailsWithoutRetries() throws Exception {
        Queues queues = start(config(), worker("invoices", Invoice.class, (invoice, job) -> { }));
        queues.store().add(new QueueStore.NewJob("invoices", "bad", "{\"number\":\"not a number\"}", 0, 3, "none",
            java.time.Instant.now(), java.time.Instant.now()));

        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queues.counts("invoices").get(State.FAILED) == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        QueueStore.View failed = queues.jobs("invoices", State.FAILED, 1).getFirst();
        assertEquals(1, failed.attempts());
        assertTrue(failed.error().startsWith("The payload isn't a Invoice"), failed.error());
    }

    @Test
    void aPermanentFailureFailsTheJobWithoutRetries() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Queues queues = start(config("--marlin.queues.emails.backoff=none"), worker("emails", Email.class, (email, job) -> {
            runs.incrementAndGet();
            throw new PermanentFailure("550 No such mailbox: " + email.to());
        }));
        queues.of("emails", Email.class).job(new Email("nobody@example.com")).attempts(5).add();

        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queues.counts("emails").get(State.FAILED) == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertEquals(1L, queues.counts("emails").get(State.FAILED));
        assertEquals(1, runs.get());
        QueueStore.View failed = queues.jobs("emails", State.FAILED, 1).getFirst();
        assertTrue(failed.error().contains("550 No such mailbox"), failed.error());
    }

    /** An app's own exception that can't succeed on a retry. */
    static final class MailboxGone extends RuntimeException {
        MailboxGone(String message) {
            super(message);
        }
    }

    @Test
    void aNotRetryableExceptionFailsTheJobWithoutRetries() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Queues queues = Queues.builder().fromConfig(config("--marlin.queues.emails.backoff=none")).build();
        started.add(queues);
        dev.blackmarlin.core.errors.Errors errors = new dev.blackmarlin.core.errors.Errors();
        errors.notRetryable(MailboxGone.class);
        queues.errors(errors);
        queues.attach(List.of(worker("emails", Email.class, (email, job) -> {
            runs.incrementAndGet();
            throw new MailboxGone("No mailbox for " + email.to());
        })), null);
        queues.onStart();
        queues.of("emails", Email.class).job(new Email("nobody@example.com")).attempts(5).add();

        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queues.counts("emails").get(State.FAILED) == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertEquals(1L, queues.counts("emails").get(State.FAILED));
        assertEquals(1, runs.get(), "no retries");
        assertTrue(!errors.retryable(new PermanentFailure("x")), "the app's rules learn PermanentFailure too");
    }

    @Test
    void aModuleCanBringItsOwnWorkerBeforeOrAfterTheStart() throws Exception {
        List<String> sent = new CopyOnWriteArrayList<>();
        Queues queues = Queues.builder().fromConfig(config()).build();
        started.add(queues);
        queues.worker("mail", Email.class, (email, job) -> sent.add("mail:" + email.to()), "marlin-mail", 2);
        queues.attach(List.of(worker("emails", Email.class, (email, job) -> sent.add("emails:" + email.to()))), null);
        queues.onStart();
        assertEquals(2, queues.concurrency("mail"));

        queues.worker("late", Email.class, (email, job) -> sent.add("late:" + email.to()), "Late", 1);
        queues.of("mail", Email.class).add(new Email("ada@example.com"));
        queues.of("late", Email.class).add(new Email("grace@example.com"));

        assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(2, sent.size());
        assertTrue(sent.containsAll(List.of("mail:ada@example.com", "late:grace@example.com")), sent.toString());

        var twice = assertThrows(IllegalStateException.class,
            () -> queues.worker("mail", Email.class, (email, job) -> { }, "Other#send", 1));
        assertTrue(twice.getMessage().contains("Queue mail has two workers: marlin-mail and Other#send"), twice.getMessage());
        var clash = assertThrows(IllegalStateException.class,
            () -> queues.attach(List.of(worker("mail", Email.class, (email, job) -> { })), null));
        assertTrue(clash.getMessage().contains("Test#mail"), clash.getMessage());
    }

    @Test
    void aQueueCarriesOneType() {
        Queues queues = start(config(), worker("emails", Email.class, (email, job) -> { }));
        var e = assertThrows(IllegalArgumentException.class, () -> queues.of("emails", Invoice.class));
        assertEquals("Queue emails carries Email (Test#emails), not Invoice (Queues.of(\"emails\", Invoice.class)). A queue has one"
            + " payload type; use another queue.", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> queues.of("e mails", Email.class));
    }

    @Test
    void jobsAddedInATransactionWaitForItsCommit() throws Exception {
        List<Runnable> pending = new ArrayList<>();
        Transactions tx = new Transactions() {
            @Override
            public <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X {
                return work.run();
            }

            @Override
            public void afterCommit(Runnable action) {
                pending.add(action);
            }
        };
        Queues queues = Queues.builder().fromConfig(config()).build();
        queues.attach(List.of(), tx);
        Queue<Email> emails = queues.of("emails", Email.class);

        emails.add(new Email("ada@example.com"));
        assertEquals(0L, emails.counts().get(State.WAITING), "not before the commit");
        pending.forEach(Runnable::run);
        assertEquals(1L, emails.counts().get(State.WAITING));
    }

    @Test
    void delayedJobsRunWhenDue() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        Queues queues = start(config("--marlin.queues.emails.poll-interval=20ms"),
            worker("emails", Email.class, (email, job) -> ran.countDown()));
        long t0 = System.nanoTime();
        queues.of("emails", Email.class).job(new Email("ada@example.com")).delay(Duration.ofMillis(200)).add();

        assertEquals(1L, queues.counts("emails").get(State.DELAYED));
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) >= 190);
    }

    @Test
    void concurrencyLimitsJobsAtOnce() throws Exception {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        // The first jobs wait until three run together, so a slow machine can't run them one by one.
        CountDownLatch together = new CountDownLatch(3);
        Queues queues = start(config("--marlin.queues.emails.concurrency=3"), worker("emails", Email.class, (email, job) -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            together.countDown();
            together.await(5, TimeUnit.SECONDS);
            Thread.sleep(10);
            now.decrementAndGet();
        }));
        Queue<Email> emails = queues.of("emails", Email.class);
        for (int i = 0; i < 12; i++) {
            emails.add(new Email(i + "@example.com"));
        }
        assertTrue(queues.awaitIdle(Duration.ofSeconds(10)));
        assertEquals(3, most.get());
        assertEquals(3, queues.concurrency("emails"));
    }

    @Test
    void concurrencyZeroOnlyAdds() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Queues queues = start(config("--marlin.queues.emails.concurrency=0"),
            worker("emails", Email.class, (email, job) -> runs.incrementAndGet()));
        queues.of("emails", Email.class).add(new Email("ada@example.com"));
        Thread.sleep(100);
        assertEquals(0, runs.get());
        assertEquals(1L, queues.counts("emails").get(State.WAITING));
    }

    @Test
    void shutdownPutsAnInterruptedJobBack() throws Exception {
        CountDownLatch began = new CountDownLatch(1);
        Queues queues = start(config("--marlin.server.shutdown-grace=100ms"), worker("emails", Email.class, (email, job) -> {
            began.countDown();
            Thread.sleep(10_000);
        }));
        queues.of("emails", Email.class).add(new Email("ada@example.com"));
        assertTrue(began.await(5, TimeUnit.SECONDS));

        queues.onStop();

        Map<State, Long> counts = queues.counts("emails");
        assertEquals(1L, counts.get(State.WAITING), "it runs again: " + counts);
        assertEquals(0L, counts.get(State.FAILED));
    }

    @Test
    void settingsMistakesNameTheKey() {
        Queues queues = Queues.builder().fromConfig(config("--marlin.queues.emails.backoff=sometimes")).build();
        var e = assertThrows(IllegalStateException.class, () -> queues.of("emails", Email.class));
        assertEquals("marlin.queues.emails.backoff is \"sometimes\", which isn't a backoff. Use exponential 1s, fixed 30s or none.",
            e.getMessage());

        Queues lease = Queues.builder().fromConfig(config("--marlin.queues.emails.lease=10ms")).build();
        assertTrue(assertThrows(IllegalStateException.class, () -> lease.of("emails", Email.class)).getMessage()
            .startsWith("marlin.queues.emails.lease is \"10ms\"; use a duration of at least 1000 ms"));
    }

    @Test
    void jobOptionsAreChecked() {
        Queue<Email> emails = Queues.builder().build().of("emails", Email.class);
        assertThrows(IllegalArgumentException.class, () -> emails.job(new Email("a")).priority(101));
        assertThrows(IllegalArgumentException.class, () -> emails.job(new Email("a")).attempts(0));
        assertThrows(IllegalArgumentException.class, () -> emails.job(new Email("a")).backoff("often"));
        assertThrows(IllegalArgumentException.class, () -> emails.add(null));
        assertFalse(emails.job(new Email("a")).id("x").add().isEmpty());
    }

    @Test
    void backoffsGrow() {
        Backoff exponential = Backoff.parse("exponential 1s");
        assertTrue(exponential.after(1).toMillis() >= 1000 && exponential.after(1).toMillis() <= 1100);
        assertTrue(exponential.after(3).toMillis() >= 4000 && exponential.after(3).toMillis() <= 4400);
        assertTrue(exponential.after(40).toMillis() <= Backoff.MAX.toMillis() * 11 / 10);
        assertEquals(Duration.ofSeconds(30), Backoff.parse("fixed 30s").after(5));
        assertEquals(Duration.ZERO, Backoff.parse("none").after(2));
        assertEquals(Backoff.parse("exponential 5s"), Backoff.parse("5s"));
    }
}
