package dev.blackmarlin.locks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Locks on the memory store: skipping, waiting, renewing, losing and releasing. */
class LocksTest {

    @Test
    void tryRunRunsOnceAndSkipsWhileHeld() {
        Locks locks = Locks.of(new MemoryLocks());
        AtomicInteger runs = new AtomicInteger();
        AtomicBoolean nested = new AtomicBoolean(true);
        assertTrue(locks.tryRun("rebuild", Duration.ofSeconds(5), () -> {
            runs.incrementAndGet();
            nested.set(locks.tryRun("rebuild", Duration.ofSeconds(5), runs::incrementAndGet));
        }));
        assertEquals(1, runs.get());
        assertFalse(nested.get(), "a second acquisition, even here, waits its turn");
        assertTrue(locks.tryRun("rebuild", Duration.ofSeconds(5), runs::incrementAndGet), "released after the first run");
    }

    @Test
    void acquireWaitsForTheHolderOrGivesUpWith409() throws Exception {
        Locks locks = Locks.of(new MemoryLocks());
        Lock first = locks.acquire("order:42", Duration.ofSeconds(5), Duration.ZERO);
        CompletableFuture<Lock> waiting = CompletableFuture.supplyAsync(
            () -> locks.acquire("order:42", Duration.ofSeconds(5), Duration.ofSeconds(5)));
        Thread.sleep(150);
        assertFalse(waiting.isDone(), "it waits while the lock is held");
        first.close();
        Lock second = waiting.get(5, TimeUnit.SECONDS);
        assertTrue(second.token() > first.token(), "the fencing token grows: " + first + ", " + second);

        LockUnavailable busy = assertThrows(LockUnavailable.class,
            () -> locks.acquire("order:42", Duration.ofSeconds(5), Duration.ofMillis(200)));
        assertEquals(409, busy.status());
        assertTrue(busy.getMessage().startsWith("Lock order:42 is held elsewhere, and it wasn't free after 200 ms."),
            busy.getMessage());
        second.close();
        second.close();
    }

    @Test
    void aHeldLockIsRenewedPastItsLease() throws Exception {
        Locks locks = Locks.of(new MemoryLocks());
        try (Lock lock = locks.acquire("feed", Duration.ofMillis(300), Duration.ZERO)) {
            Thread.sleep(900);
            assertTrue(lock.isHeld());
            assertTrue(locks.tryAcquire("feed", Duration.ofSeconds(1)).isEmpty(), "renewed, so still taken");
        }
        assertTrue(locks.tryAcquire("feed", Duration.ofSeconds(1)).isPresent(), "released on close");
    }

    @Test
    void aLockThatCantBeRenewedIsLost() throws Exception {
        MemoryLocks memory = new MemoryLocks();
        AtomicBoolean refuse = new AtomicBoolean();
        LockStore store = new LockStore() {
            @Override public long tryAcquire(String name, String owner, Duration lease) { return memory.tryAcquire(name, owner, lease); }
            @Override public boolean renew(String name, String owner, long token, Duration lease) {
                return !refuse.get() && memory.renew(name, owner, token, lease);
            }
            @Override public void release(String name, String owner, long token) { memory.release(name, owner, token); }
        };
        Locks locks = Locks.of(store);
        Lock lock = locks.acquire("feed", Duration.ofMillis(300), Duration.ZERO);
        refuse.set(true);
        Thread.sleep(400);
        assertFalse(lock.isHeld(), "another instance took it, as far as this one knows");
        lock.close();
    }

    @Test
    void stoppingReleasesWhatsHeld() {
        MemoryLocks store = new MemoryLocks();
        Locks app = Locks.of(store);
        Lock lock = app.acquire("feed", Duration.ofMinutes(5), Duration.ZERO);
        app.onStop();
        assertFalse(lock.isHeld());
        assertTrue(Locks.of(store).tryAcquire("feed", Duration.ofSeconds(1)).isPresent(), "free at once, not in 5 minutes");
    }

    @Test
    void namesAndLeasesAreChecked() {
        Locks locks = Locks.of(new MemoryLocks());
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
            () -> locks.tryAcquire(" ", Duration.ofSeconds(1)));
        assertTrue(blank.getMessage().contains("A lock name is 1 to 200 characters"), blank.getMessage());
        IllegalArgumentException shortLease = assertThrows(IllegalArgumentException.class,
            () -> locks.tryAcquire("feed", Duration.ofMillis(10)));
        assertTrue(shortLease.getMessage().contains("needs a lease of at least 100 ms"), shortLease.getMessage());
    }
}
