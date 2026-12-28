package dev.blackmarlin.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.queue.QueueStore.Claimed;
import dev.blackmarlin.queue.QueueStore.NewJob;
import dev.blackmarlin.queue.QueueStore.State;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What every QueueStore does; each store's test class runs these against it. */
abstract class QueueStoreContract {

    static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");
    static final Instant LEASE = NOW.plusSeconds(30);

    QueueStore store;
    String queue;

    abstract QueueStore store();

    @BeforeEach
    void fresh() {
        store = store();
        queue = "q-" + UUID.randomUUID().toString().substring(0, 8);
    }

    NewJob job(String id, int priority, Instant runAt) {
        return new NewJob(queue, id, "{\"n\":\"" + id + "\"}", priority, 3, "exponential 1s", runAt, NOW);
    }

    Optional<Claimed> claim(String owner) {
        return store.claim(queue, NOW, LEASE, owner);
    }

    static final String TRACE = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01 vendor=x, other=y";

    @Test
    void aJobKeepsTheTraceItWasAddedIn() {
        store.add(new NewJob(queue, "traced", "{}", 0, 3, "none", NOW, NOW, TRACE));
        store.add(job("untraced", -1, NOW));
        assertEquals(TRACE, claim("w").orElseThrow().trace());
        assertNull(claim("w").orElseThrow().trace());
    }

    @Test
    void jobsRunByPriorityThenInOrderOfArrival() {
        store.add(job("a", 0, NOW));
        store.add(job("b", 5, NOW));
        store.add(job("c", 0, NOW));
        store.add(job("d", -3, NOW));
        store.add(job("e", 5, NOW));

        List<String> order = new ArrayList<>();
        for (Optional<Claimed> c = claim("w"); c.isPresent(); c = claim("w")) {
            order.add(c.get().id());
        }
        assertEquals(List.of("b", "e", "a", "c", "d"), order);
    }

    @Test
    void aClaimCarriesTheJob() {
        store.add(job("a", 0, NOW));
        Claimed c = claim("w").orElseThrow();
        assertEquals("{\"n\":\"a\"}", c.payload());
        assertEquals(1, c.attempt());
        assertEquals(3, c.maxAttempts());
        assertEquals("exponential 1s", c.backoff());
        assertEquals(NOW, c.addedAt());
        assertEquals(queue, c.queue());
        assertTrue(claim("w").isEmpty(), "each job is claimed once");
    }

    @Test
    void aJobIdIsAddedOnce() {
        assertTrue(store.add(job("welcome:7", 0, NOW)));
        assertFalse(store.add(job("welcome:7", 9, NOW)));
        assertEquals(1L, store.counts(queue, NOW).get(State.WAITING));
    }

    @Test
    void delayedJobsWaitUntilDue() {
        store.add(job("later", 0, NOW.plusSeconds(60)));
        assertTrue(claim("w").isEmpty());
        assertEquals(1L, store.counts(queue, NOW).get(State.DELAYED));
        assertEquals("later", store.list(queue, State.DELAYED, 10, NOW).getFirst().id());

        Instant due = NOW.plusSeconds(61);
        assertEquals(1L, store.counts(queue, due).get(State.WAITING));
        assertEquals("later", store.claim(queue, due, due.plusSeconds(30), "w").orElseThrow().id());
    }

    @Test
    void onlyTheOwnerFinishesAJob() {
        store.add(job("a", 0, NOW));
        claim("one");
        assertFalse(store.complete(queue, "a", "two", NOW));
        assertTrue(store.complete(queue, "a", "one", NOW.plusSeconds(1)));
        assertFalse(store.complete(queue, "a", "one", NOW.plusSeconds(1)), "once");

        Map<State, Long> counts = store.counts(queue, NOW);
        assertEquals(0L, counts.get(State.ACTIVE));
        assertEquals(1L, counts.get(State.COMPLETED));
        QueueStore.View done = store.list(queue, State.COMPLETED, 10, NOW).getFirst();
        assertEquals(NOW.plusSeconds(1), done.finishedAt());
        assertNull(done.error());
    }

    @Test
    void aReleasedJobRunsAgainWithItsAttemptsCounted() {
        store.add(job("a", 0, NOW));
        claim("w");
        assertTrue(store.release(queue, "a", "w", NOW.plusSeconds(2), NOW, "java.io.IOException: timeout"));
        assertTrue(claim("w").isEmpty(), "it waits for its backoff");
        assertEquals("java.io.IOException: timeout", store.list(queue, State.DELAYED, 10, NOW).getFirst().error());

        Instant later = NOW.plusSeconds(3);
        Claimed again = store.claim(queue, later, later.plusSeconds(30), "w").orElseThrow();
        assertEquals(2, again.attempt());
    }

    @Test
    void failedJobsStayUntilRetried() {
        store.add(job("a", 0, NOW));
        claim("w");
        assertTrue(store.fail(queue, "a", "w", NOW, "boom"));
        QueueStore.View failed = store.list(queue, State.FAILED, 10, NOW).getFirst();
        assertEquals("boom", failed.error());
        assertEquals(1, failed.attempts());

        assertTrue(store.requeue(queue, "a", NOW));
        assertFalse(store.requeue(queue, "a", NOW), "it isn't failed any more");
        assertEquals(1, claim("w").orElseThrow().attempt(), "attempts start again");
    }

    @Test
    void jobsOfAStoppedInstanceAreTakenBack() {
        NewJob lastChance = new NewJob(queue, "last", "{}", 0, 1, "none", NOW, NOW);
        store.add(job("a", 0, NOW));
        store.add(lastChance);
        claim("gone");
        claim("gone");

        assertEquals(0, store.reclaim(queue, NOW.plusSeconds(10), "stalled"), "leases still running");
        assertEquals(2, store.reclaim(queue, LEASE.plusSeconds(1), "stalled"));

        Map<State, Long> counts = store.counts(queue, LEASE.plusSeconds(1));
        assertEquals(1L, counts.get(State.WAITING), "a has attempts left");
        assertEquals(1L, counts.get(State.FAILED), "last had one attempt");
        assertEquals("stalled", store.list(queue, State.FAILED, 10, LEASE).getFirst().error());
        assertFalse(store.complete(queue, "a", "gone", LEASE), "the old owner lost it");
    }

    @Test
    void aRunningJobKeepsItsLease() {
        store.add(job("a", 0, NOW));
        claim("w");
        store.extend(queue, List.of("a"), NOW.plusSeconds(90), "w");
        store.extend(queue, List.of("a"), NOW.plusSeconds(500), "thief");
        assertEquals(0, store.reclaim(queue, NOW.plusSeconds(60), "stalled"));
        assertEquals(1, store.reclaim(queue, NOW.plusSeconds(91), "stalled"));
    }

    @Test
    void finishedJobsAreTrimmed() {
        for (int i = 0; i < 5; i++) {
            store.add(job("c" + i, 0, NOW));
            claim("w");
            store.complete(queue, "c" + i, "w", NOW.plusSeconds(i));
        }
        for (int i = 0; i < 3; i++) {
            store.add(job("f" + i, 0, NOW));
            claim("w");
            store.fail(queue, "f" + i, "w", NOW.plusSeconds(i), "x");
        }
        store.trim(queue, 2, 1);

        assertEquals(List.of("c4", "c3"), store.list(queue, State.COMPLETED, 10, NOW).stream().map(QueueStore.View::id).toList());
        assertEquals(List.of("f2"), store.list(queue, State.FAILED, 10, NOW).stream().map(QueueStore.View::id).toList());
        assertTrue(store.add(job("c0", 0, NOW)), "a trimmed id can be added again");
    }

    @Test
    void jobsCanBeRemovedInAnyState() {
        store.add(job("w", 0, NOW));
        store.add(job("d", 0, NOW.plusSeconds(60)));
        assertTrue(store.remove(queue, "w"));
        assertTrue(store.remove(queue, "d"));
        assertFalse(store.remove(queue, "w"));
        assertTrue(claim("x").isEmpty());
        assertTrue(store.counts(queue, NOW.plusSeconds(120)).values().stream().allMatch(n -> n == 0));
    }

    @Test
    void manyWorkersClaimEachJobOnce() throws Exception {
        int jobs = 60;
        for (int i = 0; i < jobs; i++) {
            store.add(job("j" + i, i % 3, NOW));
        }
        Set<String> claimed = ConcurrentHashMap.newKeySet();
        AtomicInteger duplicates = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(6);
        for (int w = 0; w < 6; w++) {
            String owner = "w" + w;
            Thread.ofVirtual().start(() -> {
                try {
                    for (Optional<Claimed> c = claim(owner); c.isPresent(); c = claim(owner)) {
                        if (!claimed.add(c.get().id())) {
                            duplicates.incrementAndGet();
                        }
                        store.complete(queue, c.get().id(), owner, NOW);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, duplicates.get());
        assertEquals(jobs, claimed.size());
        assertEquals((long) jobs, store.counts(queue, NOW).get(State.COMPLETED));
    }

    static Duration seconds(int n) {
        return Duration.ofSeconds(n);
    }
}
