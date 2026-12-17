package dev.blackmarlin.core.http;

import java.util.Optional;

/**
 * Holds the current request in a {@link ScopedValue}, so code deep in a call stack can reach it
 * without passing it along. Bound for the duration of each request on its virtual thread.
 */
public final class RequestScope {

    static final ScopedValue<Context> CURRENT = ScopedValue.newInstance();

    private RequestScope() {
    }

    public static Context current() {
        if (!CURRENT.isBound()) {
            throw new IllegalStateException("No request is in progress on this thread.");
        }
        return CURRENT.get();
    }

    public static Optional<Context> find() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    /**
     * Returns {@code task} wrapped so it runs with the current request bound, for work handed to
     * another thread. Scoped values aren't inherited by new threads, so {@code Async.async} uses
     * this to keep {@link Context#current()} working inside tasks. Without a current request the
     * task is returned unchanged.
     *
     * @param <T>  the task's result type
     * @param task the work to run elsewhere
     * @return a task that binds this request while it runs
     */
    public static <T> java.util.concurrent.Callable<T> carry(java.util.concurrent.Callable<T> task) {
        if (!CURRENT.isBound()) {
            return task;
        }
        Context ctx = CURRENT.get();
        return () -> ScopedValue.where(CURRENT, ctx).call(task::call);
    }
}
