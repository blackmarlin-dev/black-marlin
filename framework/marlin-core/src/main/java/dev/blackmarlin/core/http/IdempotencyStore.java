package dev.blackmarlin.core.http;

import java.time.Duration;
import java.util.Map;

/**
 * Where {@code @Idempotent} routes keep responses, keyed by the client's {@code Idempotency-Key}.
 * The default, {@link InMemoryIdempotencyStore}, serves one instance. Several instances behind a
 * load balancer need a shared implementation, set with {@code app.idempotencyStore(...)}.
 *
 * <p>Implementations must make {@link #claim} atomic: two requests racing with one key must not
 * both get {@link Claimed}.
 */
public interface IdempotencyStore {

    /**
     * Claims a key for a request, or reports what's already stored under it.
     *
     * @param key         the store key: caller, route and the client's key
     * @param fingerprint a hash of the request, to spot a key reused for a different request
     * @param ttl         how long the claim lasts if the request never finishes
     * @return what the caller should do
     */
    Claim claim(String key, String fingerprint, Duration ttl);

    /**
     * Stores the response of a claimed key, to replay for retries.
     *
     * @param key      the key passed to {@link #claim}
     * @param response the response sent
     * @param ttl      how long to keep it
     */
    void complete(String key, StoredResponse response, Duration ttl);

    /**
     * Forgets a claimed key after its request failed, so the client can retry it.
     *
     * @param key the key passed to {@link #claim}
     */
    void release(String key);

    /** The outcome of {@link #claim}. */
    sealed interface Claim permits Claimed, InProgress, Completed, Mismatch {
    }

    /** The key is new: run the request. */
    record Claimed() implements Claim {
    }

    /** Another request with this key is still running. */
    record InProgress() implements Claim {
    }

    /**
     * A request with this key already finished: replay its response.
     *
     * @param response the stored response
     */
    record Completed(StoredResponse response) implements Claim {
    }

    /** The key was used for a different request. */
    record Mismatch() implements Claim {
    }

    /**
     * A response as sent, to replay.
     *
     * @param status  the status code
     * @param headers the response headers
     * @param body    the body bytes
     */
    record StoredResponse(int status, Map<String, String> headers, byte[] body) {

        public StoredResponse {
            headers = Map.copyOf(headers);
            body = body.clone();
        }

        @Override
        public byte[] body() {
            return body.clone();
        }
    }
}
