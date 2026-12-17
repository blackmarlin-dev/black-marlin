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
}
