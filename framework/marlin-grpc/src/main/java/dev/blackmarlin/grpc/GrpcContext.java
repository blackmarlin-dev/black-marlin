package dev.blackmarlin.grpc;

import dev.blackmarlin.core.access.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The rpc being handled: its full method name, its metadata (headers), its deadline and the
 * signed-in caller. Take it as the last parameter of a {@link GrpcService} method.
 *
 * @param method   the full method name, such as {@code shop.Greeter/SayHello}
 * @param metadata the call's metadata, by lower-case key; binary ({@code -bin}) keys are left out
 * @param deadline when the client stops waiting, if it set a deadline
 * @param caller   who called, if the rpc isn't {@code @Public} or the caller signed in anyway
 */
public record GrpcContext(String method, Map<String, List<String>> metadata, Optional<Instant> deadline,
                          Optional<Principal> caller) {

    /** Bound while a {@link GrpcService} method runs. */
    static final ScopedValue<GrpcContext> CURRENT = ScopedValue.newInstance();

    public GrpcContext {
        metadata = Map.copyOf(metadata);
    }

    /**
     * The rpc this thread is handling, for code a {@link GrpcService} method calls. A
     * {@link GrpcChannel} reads it to give outgoing calls what's left of the deadline.
     */
    public static Optional<GrpcContext> current() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    /** The first value of a metadata key, matched without regard to case. */
    public Optional<String> header(String key) {
        List<String> values = metadata.get(key.toLowerCase(java.util.Locale.ROOT));
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }
}
