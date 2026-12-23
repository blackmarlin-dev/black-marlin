package dev.blackmarlin.locks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** What every {@link LockStore} does; each store's test runs it. */
abstract class LockStoreContract {

    abstract LockStore store();

    private static String name() {
        return "contract-" + UUID.randomUUID();
    }

    @Test
    void oneOwnerAtATimeAndTokensGrow() {
        LockStore store = store();
        String name = name();
        long first = store.tryAcquire(name, "a", Duration.ofSeconds(30));
        assertTrue(first > 0, "taken: " + first);
        assertEquals(-1, store.tryAcquire(name, "b", Duration.ofSeconds(30)), "held by a");
        assertTrue(store.tryAcquire(name(), "b", Duration.ofSeconds(30)) > 0, "another name is separate");

        store.release(name, "a", first);
        long second = store.tryAcquire(name, "b", Duration.ofSeconds(30));
        assertTrue(second > first, "the token grows after a release: " + first + " then " + second);
    }

    @Test
    void aLapsedLeaseIsTakenOverAndTheOldOwnerCantRenewOrRelease() throws Exception {
        LockStore store = store();
        String name = name();
        long old = store.tryAcquire(name, "a", Duration.ofMillis(300));
        Thread.sleep(600);
        long taken = store.tryAcquire(name, "b", Duration.ofSeconds(30));
        assertTrue(taken > old, "b takes the lapsed lock with a higher token");
        assertFalse(store.renew(name, "a", old, Duration.ofSeconds(30)), "a lost it");
        store.release(name, "a", old);
        assertEquals(-1, store.tryAcquire(name, "c", Duration.ofSeconds(30)), "a's late release doesn't free b's lock");
    }

    @Test
    void renewingKeepsTheLock() throws Exception {
        LockStore store = store();
        String name = name();
        long token = store.tryAcquire(name, "a", Duration.ofMillis(800));
        for (int i = 0; i < 4; i++) {
            Thread.sleep(300);
            assertTrue(store.renew(name, "a", token, Duration.ofMillis(800)), "renewal " + i);
        }
        assertEquals(-1, store.tryAcquire(name, "b", Duration.ofSeconds(30)), "still held after 1.2 s of 800 ms leases");
        assertFalse(store.renew(name, "a", token + 1, Duration.ofSeconds(1)), "the token must match");
    }

    @Test
    void theHolderIsShownWhileHeld() {
        LockStore store = store();
        String name = name();
        assertTrue(store.holder(name).isEmpty(), "free before");
        long token = store.tryAcquire(name, "web-1-abcd1234-0001", Duration.ofSeconds(30));
        LockHolder holder = store.holder(name).orElseThrow();
        assertEquals("web-1-abcd1234-0001", holder.owner());
        assertEquals("web-1-abcd1234", holder.instance());
        assertEquals(token, holder.token());
        assertTrue(holder.leaseLeftMs() > 20_000 && holder.leaseLeftMs() <= 30_000, "lease left: " + holder.leaseLeftMs());
        store.release(name, "web-1-abcd1234-0001", token);
        assertTrue(store.holder(name).isEmpty(), "free after release");
    }

    @Test
    void racingOwnersGetOneWinner() throws Exception {
        LockStore store = store();
        String name = name();
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<Long>> tries = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String owner = "racer-" + i;
                tries.add(pool.submit(() -> {
                    start.await();
                    return store.tryAcquire(name, owner, Duration.ofSeconds(30));
                }));
            }
            start.countDown();
            long winners = 0;
            for (Future<Long> attempt : tries) {
                winners += attempt.get() > 0 ? 1 : 0;
            }
            assertEquals(1, winners, "exactly one owner takes a new lock");
        }
    }
}
