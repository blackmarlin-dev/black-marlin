package dev.blackmarlin.client;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * When a failed call is tried again. Only calls that are safe to repeat are retried: GET, HEAD,
 * OPTIONS, PUT and DELETE, and any call with an {@code Idempotency-Key} header. They are retried
 * when the connection fails or the answer is 429, 502, 503 or 504. A call that couldn't connect
 * is retried whatever its method, because the service never saw it.
 *
 * <p>Waits grow exponentially from {@code delay}, with full jitter, up to {@code maxDelay}. A
 * {@code Retry-After} header is honoured when it asks for no more than {@code maxDelay}; a longer
 * one ends the retries.
 *
 * @param retries  how many times to try again after the first attempt
 * @param delay    the wait before the first retry, doubled for each one after
 * @param maxDelay the longest wait between attempts
 */
public record Retry(int retries, Duration delay, Duration maxDelay) {

    public Retry {
        if (retries < 0) {
            throw new IllegalArgumentException("retries can't be negative: use Retry.none() for no retries.");
        }
        if (delay == null || delay.isNegative() || maxDelay == null || maxDelay.compareTo(delay) < 0) {
            throw new IllegalArgumentException("Retry needs 0 <= delay <= maxDelay, such as Retry.of(2) (100ms up to 5s).");
        }
    }

    /** No retries. */
    public static Retry none() {
        return new Retry(0, Duration.ZERO, Duration.ZERO);
    }

    /** {@code retries} retries, waiting from 100 ms up to 5 s. */
    public static Retry of(int retries) {
        return new Retry(retries, Duration.ofMillis(100), Duration.ofSeconds(5));
    }

    /** The wait before retry number {@code retry} (1 for the first). */
    Duration backoff(int retry) {
        long cap = Math.min(maxDelay.toMillis(), delay.toMillis() << Math.min(20, retry - 1));
        return cap <= 0 ? Duration.ZERO : Duration.ofMillis(ThreadLocalRandom.current().nextLong(cap / 2, cap + 1));
    }
}
