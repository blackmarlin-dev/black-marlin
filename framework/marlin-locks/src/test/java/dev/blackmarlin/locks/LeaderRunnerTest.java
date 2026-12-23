package dev.blackmarlin.locks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** Leaders on two "instances": two Locks sharing one store. */
class LeaderRunnerTest {

    private static Config config(String... args) {
        return Config.load(Path.of("build", "no-config"), args, Map.of(), LeaderRunnerTest.class.getClassLoader());
    }

    private static LeaderRunner runner(Locks locks, String source, Leaders.Task task) {
        return new LeaderRunner(config(), locks, List.of(new Leaders.Definition("feed", task, source, Duration.ofMillis(300))));
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("Timed out waiting: " + what);
            }
            Thread.sleep(10);
        }
    }

    /** A leader method that runs until interrupted, noting which instance runs it. */
    private static Leaders.Task looping(String who, List<String> leading, AtomicInteger running, AtomicInteger most) {
        return () -> {
            leading.add(who);
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                while (true) {
                    Thread.sleep(5);
                }
            } finally {
                running.decrementAndGet();
            }
        };
    }

    @Test
    void oneInstanceLeadsAndTheOtherTakesOverWhenItStops() throws Exception {
        MemoryLocks store = new MemoryLocks();
        Locks a = Locks.of(store);
        Locks b = Locks.of(store);
        List<String> leading = new CopyOnWriteArrayList<>();
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        LeaderRunner first = runner(a, "A", looping("a", leading, running, most));
        LeaderRunner second = runner(b, "B", looping("b", leading, running, most));
        first.onStart();
        await(() -> leading.size() == 1, "a leader");
        second.onStart();
        Thread.sleep(500);
        assertEquals(List.of("a"), leading, "one leader while the first holds the lock");

        first.onStop();
        await(() -> leading.size() == 2, "the second instance to take over");
        assertEquals(List.of("a", "b"), leading);
        assertEquals(1, most.get(), "never two at once");
        assertEquals("leading", second.status().getFirst().get("state"));
        second.onStop();
        a.onStop();
        b.onStop();
    }

    @Test
    void aLostLockInterruptsTheLeader() throws Exception {
        AtomicBoolean refuse = new AtomicBoolean();
        MemoryLocks memory = new MemoryLocks();
        LockStore store = new LockStore() {
            public long tryAcquire(String name, String owner, Duration lease) {
                return refuse.get() ? -1 : memory.tryAcquire(name, owner, lease);
            }

            public boolean renew(String name, String owner, long token, Duration lease) {
                return !refuse.get() && memory.renew(name, owner, token, lease);
            }

            public void release(String name, String owner, long token) {
                memory.release(name, owner, token);
            }
        };
        Locks locks = Locks.of(store);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicBoolean started = new AtomicBoolean();
        LeaderRunner runner = runner(locks, "A", () -> {
            started.set(true);
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        runner.onStart();
        await(started::get, "the leader to start");
        refuse.set(true);
        await(interrupted::get, "the leader to be interrupted once its lock is lost");
        await(() -> "waiting".equals(runner.status().getFirst().get("state")), "back to waiting");
        runner.onStop();
        locks.onStop();
    }

    @Test
    void aLeaderThatReturnsOrThrowsReleasesTheLockAndRunsAgain() throws Exception {
        Locks locks = Locks.of(new MemoryLocks());
        AtomicInteger runs = new AtomicInteger();
        LeaderRunner runner = runner(locks, "A", () -> {
            if (runs.incrementAndGet() == 1) {
                throw new IllegalStateException("feed down");
            }
        });
        runner.onStart();
        await(() -> runs.get() >= 2, "a run after the one that threw");
        Map<String, Object> status = runner.status().getFirst();
        assertEquals("java.lang.IllegalStateException: feed down", status.get("lastError"));
        assertTrue(((Number) status.get("terms")).longValue() >= 2);
        runner.onStop();
        assertTrue(locks.held().isEmpty(), "released after each run");
        locks.onStop();
    }

    @Test
    void stoppingInterruptsTheLeaderAndReleasesTheLock() throws Exception {
        MemoryLocks store = new MemoryLocks();
        Locks locks = Locks.of(store);
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean interrupted = new AtomicBoolean();
        LeaderRunner runner = runner(locks, "A", () -> {
            started.set(true);
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        runner.onStart();
        await(started::get, "the leader to start");
        assertTrue(locks.holder("feed").isPresent());
        assertEquals(locks.instance(), locks.holder("feed").orElseThrow().instance());
        runner.onStop();
        assertTrue(interrupted.get());
        assertFalse(store.holder("feed").isPresent(), "released on stop");
        assertEquals("stopped", runner.status().getFirst().get("state"));
        locks.onStop();
    }

    @Test
    void leadersAreOffInTheTestProfile() throws Exception {
        Locks locks = Locks.of(new MemoryLocks());
        AtomicBoolean ran = new AtomicBoolean();
        LeaderRunner runner = new LeaderRunner(config("--profile=test"), locks,
            List.of(new Leaders.Definition("feed", () -> ran.set(true), "A", Duration.ofSeconds(1))));
        runner.onStart();
        Thread.sleep(200);
        assertFalse(ran.get());
        assertFalse(runner.enabled());
        assertEquals("off", runner.status().getFirst().get("state"));
        runner.onStop();
        locks.onStop();
    }
}
