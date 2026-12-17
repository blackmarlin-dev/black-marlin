package dev.blackmarlin.core.async;

import dev.blackmarlin.core.http.RequestScope;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadFactory;

/**
 * {@code async} and {@code await} for Java, on virtual threads. Import statically:
 *
 * <pre>{@code
 * import static dev.blackmarlin.core.async.Async.*;
 *
 * var user = async(() -> users.find(id));       // starts now, on its own virtual thread
 * var list = async(() -> orders.forUser(id));   // runs at the same time
 * return new Profile(await(user), await(list)); // waits for both
 * }</pre>
 *
 * <p>Plain sequential code doesn't need this: every request already runs on a virtual thread, so
 * a blocking call parks cheaply, the way {@code await} does in Node. Use {@code async} to run
 * several things at once.
 *
 * <p>Tasks keep the current request, so {@code Context.current()} works inside them. Unchecked
 * exceptions are rethrown by {@code await} unchanged; checked ones arrive wrapped in
 * {@link AsyncException}.
 */
public final class Async {

    private static final ThreadFactory THREADS = Thread.ofVirtual().name("marlin-async-", 0).factory();

    /** A task with no result. */
    @FunctionalInterface
    public interface Task {
        /**
         * Runs the task.
         *
         * @throws Exception anything; {@code await} rethrows it
         */
        void run() throws Exception;
    }

    private Async() {
    }

    /**
     * Starts {@code task} on a new virtual thread.
     *
     * @param <T>  the result type
     * @param task the work
     * @return a promise of its result
     */
    public static <T> Promise<T> async(Callable<T> task) {
        Callable<T> carried = RequestScope.carry(task);
        CompletableFuture<T> future = new CompletableFuture<>();
        THREADS.newThread(() -> {
            try {
                future.complete(carried.call());
            } catch (Throwable error) {
                future.completeExceptionally(error);
            }
        }).start();
        return new Promise<>(future);
    }

    /**
     * Starts {@code task}, which returns nothing, on a new virtual thread.
     *
     * @param task the work
     * @return a promise that resolves with {@code null} when it's done
     */
    public static Promise<Void> async(Task task) {
        return async(() -> {
            task.run();
            return null;
        });
    }

    /**
     * Waits for the promise and returns its value, or rethrows its failure.
     *
     * @param <T>     the value's type
     * @param promise what to wait for
     * @return the value
     */
    public static <T> T await(Promise<T> promise) {
        return promise.join(null);
    }

    /**
     * {@link #await(Promise)} with a limit.
     *
     * @param <T>     the value's type
     * @param promise what to wait for
     * @param timeout how long to wait
     * @return the value
     * @throws AsyncTimeoutException if it takes longer
     */
    public static <T> T await(Promise<T> promise, Duration timeout) {
        return promise.join(timeout);
    }

    /**
     * Waits for a {@code CompletionStage}, such as a {@code CompletableFuture} from an async client.
     *
     * @param <T>   the value's type
     * @param stage what to wait for
     * @return the value
     */
    public static <T> T await(CompletionStage<T> stage) {
        return Promise.from(stage).join(null);
    }
}
