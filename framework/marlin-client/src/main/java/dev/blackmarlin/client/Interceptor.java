package dev.blackmarlin.client;

/**
 * Sees every attempt of every call a client makes, to add headers, sign requests, log or answer
 * from a cache. Interceptors run in the order they were added, inside retries: each attempt goes
 * through them again, so a signature made here is fresh on each try.
 *
 * <pre>{@code
 * Http http = Http.builder()
 *     .baseUrl("https://api.example.com")
 *     .intercept((request, chain) -> {
 *         request.header("X-Signature", sign(request.method(), request.uri(), request.body()));
 *         return chain.proceed(request);
 *     })
 *     .build();
 * }</pre>
 */
@FunctionalInterface
public interface Interceptor {

    Response intercept(OutgoingRequest request, Chain chain);

    /** The rest of the interceptors, then the network. */
    @FunctionalInterface
    interface Chain {
        Response proceed(OutgoingRequest request);
    }
}
