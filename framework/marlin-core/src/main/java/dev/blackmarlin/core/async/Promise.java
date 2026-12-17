package dev.blackmarlin.core.async;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A value that arrives later, like a JavaScript {@code Promise}. Start work with
 * {@link Async#async}, wait for it with {@link Async#await}; promises started together run at the
 * same time on virtual threads.
 *
 * <pre>{@code
 * Promise<User> user = async(() -> users.find(id));
 * Promise<List<Order>> list = async(() -> orders.forUser(id));
 * return new Profile(await(user), await(list));
 * }</pre>
 *
 * <p>A route method can also return a {@code Promise<T>}; the generated wiring awaits it and
 * responds with the value. Backed by {@link CompletableFuture}; convert with {@link #from} and
 * {@link #toCompletableFuture()}.
 *
 * @param <T> the value's type
 */
public final class Promise<T> {

    final CompletableFuture<T> future;

    Promise(CompletableFuture<T> future) {
        this.future = future;
    }

    // ---------------------------------------------------------------- creating

    /**
     * @param <T>   the value's type
     * @param value the value
     * @return a promise that has already resolved, like {@code Promise.resolve}
     */
    public static <T> Promise<T> resolve(T value) {
        return new Promise<>(CompletableFuture.completedFuture(value));
    }

    /**
     * @param <T>   the value's type
     * @param error why it failed
     * @return a promise that has already failed, like {@code Promise.reject}
     */
    public static <T> Promise<T> reject(Throwable error) {
        return new Promise<>(CompletableFuture.failedFuture(error));
    }

    /**
     * Adapts a {@code CompletionStage}, such as a {@code CompletableFuture} from an async client.
     *
     * @param <T>   the value's type
     * @param stage the stage to follow
     * @return a promise that settles when the stage does
     */
    public static <T> Promise<T> from(CompletionStage<T> stage) {
        CompletableFuture<T> future = new CompletableFuture<>();
        stage.whenComplete((value, error) -> {
            if (error != null) {
                future.completeExceptionally(unwrap(error));
            } else {
                future.complete(value);
            }
        });
        return new Promise<>(future);
    }

    /**
     * Waits for every promise, like {@code Promise.all}: resolves with the values in order, or
     * fails as soon as one fails.
     *
     * @param <T>      the values' type
     * @param promises the promises
     * @return a promise of every value
     */
    @SafeVarargs
    public static <T> Promise<List<T>> all(Promise<? extends T>... promises) {
        List<Promise<? extends T>> list = new ArrayList<>(promises.length);
        for (Promise<? extends T> promise : promises) {
            list.add(promise);
        }
        return all(list);
    }

    /**
     * {@link #all(Promise[])} for a collection.
     *
     * @param <T>      the values' type
     * @param promises the promises
     * @return a promise of every value
     */
    public static <T> Promise<List<T>> all(Collection<? extends Promise<? extends T>> promises) {
        List<Promise<? extends T>> list = List.copyOf(promises);
        CompletableFuture<List<T>> result = new CompletableFuture<>();
        if (list.isEmpty()) {
            result.complete(List.of());
            return new Promise<>(result);
        }
        List<T> values = new ArrayList<>(Collections.nCopies(list.size(), null));
        AtomicInteger remaining = new AtomicInteger(list.size());
        for (int i = 0; i < list.size(); i++) {
            int index = i;
            list.get(i).future.whenComplete((value, error) -> {
                if (error != null) {
                    result.completeExceptionally(unwrap(error));
                    return;
                }
                synchronized (values) {
                    values.set(index, value);
                }
                if (remaining.decrementAndGet() == 0) {
                    synchronized (values) {
                        result.complete(Collections.unmodifiableList(new ArrayList<>(values)));
                    }
                }
            });
        }
        return new Promise<>(result);
    }

    /**
     * Settles like whichever promise settles first, like {@code Promise.race}.
     *
     * @param <T>      the values' type
     * @param promises the promises; at least one
     * @return the first result or failure
     */
    @SafeVarargs
    public static <T> Promise<T> race(Promise<? extends T>... promises) {
        if (promises.length == 0) {
            throw new IllegalArgumentException("Promise.race needs at least one promise.");
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        for (Promise<? extends T> p : promises) {
            p.future.whenComplete((value, error) -> {
                if (error != null) {
                    result.completeExceptionally(unwrap(error));
                } else {
                    result.complete(value);
                }
            });
        }
        return new Promise<>(result);
    }

    // ---------------------------------------------------------------- chaining

    /**
     * Transforms the value when it arrives, like {@code .then(v => ...)}.
     *
     * @param <R> the new value's type
     * @param fn  the transformation
     * @return a promise of the transformed value
     */
    public <R> Promise<R> then(Function<? super T, ? extends R> fn) {
        return new Promise<>(future.thenApply(fn));
    }

    /**
     * Continues with another promise when the value arrives, like returning a promise from
     * {@code .then}.
     *
     * @param <R> the next value's type
     * @param fn  starts the next step
     * @return a promise of the next step's value
     */
    public <R> Promise<R> flatMap(Function<? super T, Promise<R>> fn) {
        return new Promise<>(future.thenCompose(value -> fn.apply(value).future));
    }

    /**
     * Replaces a failure with a value, like {@code .catch(e => ...)}.
     *
     * @param fn produces the fallback from the error
     * @return a promise that resolves either way
     */
    public Promise<T> recover(Function<? super Throwable, ? extends T> fn) {
        return new Promise<>(future.exceptionally(error -> fn.apply(unwrap(error))));
    }

    /**
     * Replaces failures of one type with a value; other failures pass through.
     *
     * @param <X>  the failure type to handle
     * @param type the failure type to handle
     * @param fn   produces the fallback from the error
     * @return a promise that resolves for {@code X} failures
     */
    public <X extends Throwable> Promise<T> recover(Class<X> type, Function<? super X, ? extends T> fn) {
        CompletableFuture<T> result = new CompletableFuture<>();
        future.whenComplete((value, error) -> {
            Throwable cause = error == null ? null : unwrap(error);
            if (cause == null) {
                result.complete(value);
            } else if (type.isInstance(cause)) {
                try {
                    result.complete(fn.apply(type.cast(cause)));
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            } else {
                result.completeExceptionally(cause);
            }
        });
        return new Promise<>(result);
    }

    /**
     * Runs {@code action} once the promise settles either way, like {@code .finally}.
     *
     * @param action what to run
     * @return a promise that settles like this one
     */
    public Promise<T> whenDone(Runnable action) {
        return new Promise<>(future.whenComplete((value, error) -> action.run()));
    }

    /**
     * Fails with {@link AsyncTimeoutException} unless this settles within {@code timeout}. The
     * work itself keeps running.
     *
     * @param timeout the limit
     * @return a promise that settles like this one, or times out
     */
    public Promise<T> timeout(Duration timeout) {
        CompletableFuture<T> result = new CompletableFuture<>();
        future.copy().orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS).whenComplete((value, error) -> {
            Throwable cause = error == null ? null : unwrap(error);
            if (cause instanceof TimeoutException) {
                result.completeExceptionally(new AsyncTimeoutException(timeout));
            } else if (cause != null) {
                result.completeExceptionally(cause);
            } else {
                result.complete(value);
            }
        });
        return new Promise<>(result);
    }

    // ---------------------------------------------------------------- state and interop

    /** @return whether the promise has resolved or failed */
    public boolean isDone() {
        return future.isDone();
    }

    /** @return a {@code CompletableFuture} that completes like this promise */
    public CompletableFuture<T> toCompletableFuture() {
        return future.copy();
    }

    T join(Duration timeout) {
        try {
            return timeout == null ? future.get() : future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AsyncException("Interrupted while waiting for a promise.", e);
        } catch (TimeoutException e) {
            throw new AsyncTimeoutException(timeout);
        } catch (ExecutionException e) {
            throw rethrow(e.getCause());
        }
    }

    private static RuntimeException rethrow(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (cause instanceof Error fatal) {
            throw fatal;
        }
        throw new AsyncException(cause.getClass().getSimpleName() + ": " + cause.getMessage(), cause);
    }

    static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
