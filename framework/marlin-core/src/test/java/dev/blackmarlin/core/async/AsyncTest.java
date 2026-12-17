package dev.blackmarlin.core.async;

import static dev.blackmarlin.core.async.Async.async;
import static dev.blackmarlin.core.async.Async.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AsyncTest {

    @Test
    void awaitReturnsTheValue() {
        assertEquals(42, await(async(() -> 42)));
    }

    @Test
    void tasksRunAtTheSameTime() {
        // Each task waits for the other, so this only finishes if they run concurrently.
        CountDownLatch a = new CountDownLatch(1);
        CountDownLatch b = new CountDownLatch(1);
        Promise<String> first = async(() -> {
            a.countDown();
            return b.await(5, TimeUnit.SECONDS) ? "first" : "timed out";
        });
        Promise<String> second = async(() -> {
            b.countDown();
            return a.await(5, TimeUnit.SECONDS) ? "second" : "timed out";
        });
        assertEquals(List.of("first", "second"), await(Promise.all(first, second)));
    }

    @Test
    void tasksRunOnVirtualThreads() {
        assertTrue(await(async(() -> Thread.currentThread().isVirtual())));
    }

    @Test
    void uncheckedExceptionsAreRethrownAsTheyAre() {
        HttpStatusException thrown = HttpStatusException.notFound("no such order");
        Promise<Object> failing = async(() -> {
            throw thrown;
        });
        assertSame(thrown, assertThrows(HttpStatusException.class, () -> await(failing)));
    }

    @Test
    void checkedExceptionsArriveWrapped() {
        Promise<Object> failing = async(() -> {
            throw new IOException("disk full");
        });
        AsyncException error = assertThrows(AsyncException.class, () -> await(failing));
        assertInstanceOf(IOException.class, error.getCause());
        assertEquals("IOException: disk full", error.getMessage());
    }

    @Test
    void voidTasks() {
        int[] ran = {0};
        await(async(() -> {
            ran[0]++;
        }));
        assertEquals(1, ran[0]);
    }

    @Test
    void allFailsAsSoonAsOneFails() {
        CountDownLatch never = new CountDownLatch(1);
        Promise<Object> slow = async(() -> never.await(10, TimeUnit.SECONDS));
        Promise<Object> broken = Promise.reject(new IllegalStateException("broken"));
        assertThrows(IllegalStateException.class, () -> await(Promise.all(slow, broken), Duration.ofSeconds(2)));
        never.countDown();
    }

    @Test
    void allOfNothing() {
        assertEquals(List.of(), await(Promise.all(List.<Promise<String>>of())));
    }

    @Test
    void raceTakesTheFirst() {
        CountDownLatch never = new CountDownLatch(1);
        Promise<String> slow = async(() -> never.await(10, TimeUnit.SECONDS) ? "slow" : "slow");
        assertEquals("fast", await(Promise.race(slow, Promise.resolve("fast"))));
        never.countDown();
    }

    @Test
    void awaitWithATimeout() {
        CountDownLatch never = new CountDownLatch(1);
        Promise<Boolean> slow = async(() -> never.await(10, TimeUnit.SECONDS));
        AsyncTimeoutException error = assertThrows(AsyncTimeoutException.class, () -> await(slow, Duration.ofMillis(50)));
        assertEquals(Duration.ofMillis(50), error.timeout());
        never.countDown();
    }

    @Test
    void promiseTimeout() {
        CountDownLatch never = new CountDownLatch(1);
        Promise<Boolean> slow = async(() -> never.await(10, TimeUnit.SECONDS)).timeout(Duration.ofMillis(50));
        assertThrows(AsyncTimeoutException.class, () -> await(slow));
        never.countDown();
    }

    @Test
    void chaining() {
        Promise<Integer> length = Promise.resolve("marlin").then(String::length);
        assertEquals(6, await(length));
        assertEquals("6!", await(length.flatMap(n -> async(() -> n + "!"))));
    }

    @Test
    void recoverByType() {
        Promise<String> missing = Promise.reject(HttpStatusException.notFound("gone"));
        assertEquals("fallback", await(missing.recover(HttpStatusException.class, e -> "fallback")));
        Promise<String> other = Promise.<String>reject(new IllegalStateException("other"))
            .recover(HttpStatusException.class, e -> "fallback");
        assertThrows(IllegalStateException.class, () -> await(other));
    }

    @Test
    void completionStagesFromOtherLibraries() {
        CompletableFuture<String> future = CompletableFuture.supplyAsync(() -> "from a client");
        assertEquals("from a client", await(future));
        assertEquals("from a client", await(Promise.from(future)));
    }
}
