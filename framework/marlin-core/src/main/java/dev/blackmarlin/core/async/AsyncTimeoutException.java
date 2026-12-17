package dev.blackmarlin.core.async;

import java.time.Duration;

/** A promise didn't settle within the time given to {@link Async#await(Promise, Duration)} or {@link Promise#timeout}. */
public class AsyncTimeoutException extends AsyncException {

    private final Duration timeout;

    /** @param timeout how long was waited */
    public AsyncTimeoutException(Duration timeout) {
        super("Timed out after " + timeout + ". Raise the timeout or check what the task is waiting on.", null);
        this.timeout = timeout;
    }

    /** @return how long was waited */
    public Duration timeout() {
        return timeout;
    }
}
