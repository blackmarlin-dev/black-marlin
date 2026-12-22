package dev.blackmarlin.core.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What {@code @Idempotent} adds to a route: a retry with the same {@code Idempotency-Key} header
 * gets the first response again instead of running the handler twice.
 *
 * <ul>
 *   <li>A new key runs the handler and stores its response. A response with status below 500 is
 *       stored. A 5xx or an exception releases the key, so the client can retry.</li>
 *   <li>A repeated key with the same request replays the stored response, with
 *       {@code Idempotent-Replayed: true}.</li>
 *   <li>A repeated key while the first request is still running gets 409, with
 *       {@code Retry-After}.</li>
 *   <li>A repeated key with a different method, path or body gets 422.</li>
 * </ul>
 *
 * <p>Keys are scoped by caller ({@link Context#SUBJECT}) and route, so one caller can't replay
 * another caller's response.
 */
public final class IdempotencyInterceptor implements Interceptor {

    public static final String HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";
    private static final int MAX_KEY_LENGTH = 255;

    private final Supplier<IdempotencyStore> store;
    private final boolean required;
    private final Duration ttl;

    /**
     * Creates the interceptor; generated wiring does this for each {@code @Idempotent} route.
     *
     * @param store    the store, looked up per request so the app can set it before listening
     * @param required whether a request without the header is rejected with 400
     * @param ttl      how long responses are kept
     */
    public IdempotencyInterceptor(Supplier<IdempotencyStore> store, boolean required, Duration ttl) {
        this.store = store;
        this.required = required;
        this.ttl = ttl;
    }

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        if (invocation.type() != Invocation.Type.HTTP) {
            throw new IllegalStateException("IdempotencyInterceptor is for HTTP routes, but it's applied to "
                + invocation.handler() + ", a " + invocation.type() + " call. Apply it to HTTP only; for an rpc, take an"
                + " idempotency key in the request message and check it in the method.");
        }
        if (!(invocation.context() instanceof DefaultContext ctx)) {
            throw new IllegalStateException("@Idempotent needs Black Marlin's own request context.");
        }
        String key = ctx.header(HEADER).map(String::strip).orElse("");
        if (key.isEmpty()) {
            if (required) {
                throw HttpStatusException.badRequest("This endpoint needs an " + HEADER + " header. Send a new"
                    + " unique value, such as a UUID, for each operation, and the same value when you retry it.");
            }
            return invocation.proceed();
        }
        if (key.length() > MAX_KEY_LENGTH || !key.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw HttpStatusException.badRequest(HEADER + " must be 1 to " + MAX_KEY_LENGTH
                + " visible ASCII characters, such as a UUID.");
        }
        Object subject = ctx.attribute(Context.SUBJECT);
        Route route = invocation.route();
        String storeKey = (subject == null ? "" : subject) + "\n" + route.method() + " " + route.path() + "\n" + key;

        IdempotencyStore idempotency = store.get();
        switch (idempotency.claim(storeKey, fingerprint(ctx), ttl)) {
            case IdempotencyStore.Mismatch _ -> throw new HttpStatusException(422, "This " + HEADER
                + " was already used for a different request. Send a new key for a new request.");
            case IdempotencyStore.InProgress _ -> {
                ctx.header("Retry-After", "1");
                throw new HttpStatusException(409, "A request with this " + HEADER + " is still running."
                    + " Retry when it has finished.");
            }
            case IdempotencyStore.Completed completed -> {
                replay(ctx, completed.response());
                return null;
            }
            case IdempotencyStore.Claimed _ -> {
                // A new key: run the request below.
            }
        }

        Object result;
        try {
            result = invocation.proceed();
        } catch (Throwable failure) {
            idempotency.release(storeKey);
            throw failure;
        }
        int status = ctx.finalStatus();
        if (status >= 500 || ctx.streamed()) {
            // A streamed download isn't kept for replays: a retry with the key runs again.
            idempotency.release(storeKey);
        } else {
            Map<String, String> headers = new LinkedHashMap<>(ctx.responseHeaders());
            headers.remove(DefaultContext.REQUEST_ID_HEADER);
            // Rate limit counts belong to each request, not the stored response.
            headers.keySet().removeIf(name -> name.regionMatches(true, 0, "RateLimit-", 0, 10));
            idempotency.complete(storeKey, new IdempotencyStore.StoredResponse(status, headers, ctx.responseBody()), ttl);
        }
        return result;
    }

    private static void replay(DefaultContext ctx, IdempotencyStore.StoredResponse response) {
        response.headers().forEach(ctx::header);
        ctx.header(REPLAYED_HEADER, "true");
        if (response.status() == 204) {
            ctx.noContent();
            return;
        }
        ctx.status(response.status());
        ctx.bytes(response.body(), response.headers().getOrDefault("Content-Type", "application/octet-stream"));
    }

    /** The method, path, query and body, hashed: a retry must send the same request. */
    private static String fingerprint(DefaultContext ctx) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            String rawQuery = ctx.rawQuery();
            sha.update((ctx.rawMethod() + " " + ctx.path() + "?" + (rawQuery == null ? "" : rawQuery) + "\n")
                .getBytes(StandardCharsets.UTF_8));
            sha.update(ctx.bodyBytes());
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JVM", e);
        }
    }
}
