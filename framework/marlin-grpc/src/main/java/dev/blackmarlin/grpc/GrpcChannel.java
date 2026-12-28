package dev.blackmarlin.grpc;

import dev.blackmarlin.client.Instances;
import dev.blackmarlin.client.OAuth2Tokens;
import dev.blackmarlin.client.ServiceResolver;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.metrics.Metrics;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Deadline;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.okhttp.OkHttpChannelBuilder;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Calls a gRPC service: the channel a {@link GrpcClient} provider makes its stub from.
 *
 * <pre>{@code
 * @Provides
 * @GrpcClient("billing")
 * static BillingGrpc.BillingBlockingStub billing(GrpcChannel channel) {
 *     return BillingGrpc.newBlockingStub(channel);
 * }
 * }</pre>
 *
 * It reads {@code marlin.grpc.clients.<name>.*}:
 * <ul>
 *   <li>{@code url}, {@code urls} or {@code service}: one address, instances you list, or a
 *       service name looked up as HTTP clients do (config, a discovery module such as
 *       marlin-consul, or Kubernetes DNS). {@code https} URLs use TLS with the JVM's trust store;
 *   <li>{@code deadline} (10s): how long a call may take when the stub doesn't set its own;
 *   <li>{@code token}: sent as {@code authorization: Bearer <token>}; or {@code oauth2.*} for
 *       tokens from the client credentials grant, as for HTTP clients;
 *   <li>{@code headers.<name>}: metadata sent with every call.
 * </ul>
 *
 * A call made while the app handles a gRPC call gets what's left of that call's deadline, when
 * that's sooner than its own. Calls spread over the instances round-robin, and an instance that
 * answers {@code UNAVAILABLE} is skipped for {@code marlin.discovery.eject-for} (30s). Calls are
 * never retried: whether an rpc is safe to repeat is the caller's decision.
 */
public final class GrpcChannel extends Channel implements AutoCloseable {

    /** How long a call may take when neither the stub nor {@code deadline} says. */
    public static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(10);
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TRACEPARENT = Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TRACESTATE = Metadata.Key.of("tracestate", Metadata.ASCII_STRING_MARSHALLER);

    private final String name;
    private final Instances instances;
    private final Duration deadline;
    private final String token;
    private final OAuth2Tokens tokens;
    private final Map<String, String> headers;
    private final Metrics metrics;
    private final Map<URI, ManagedChannel> channels = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private GrpcChannel(Builder b) {
        this.name = b.name;
        this.instances = b.instances;
        this.deadline = b.deadline;
        this.token = b.token;
        this.tokens = b.tokens;
        this.headers = Map.copyOf(b.headers);
        this.metrics = b.metrics;
    }

    /** The channel named {@code name}, from {@code marlin.grpc.clients.<name>.*}, with the app's metrics. */
    public static GrpcChannel fromConfig(MarlinApp app, String name) {
        return builder().fromConfig(app.config(), name).metrics(app.metrics()).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The client's name, as in {@code @GrpcClient("billing")}. */
    public String name() {
        return name;
    }

    @Override
    public String authority() {
        return instances.service();
    }

    @Override
    public <Q, R> ClientCall<Q, R> newCall(MethodDescriptor<Q, R> method, CallOptions options) {
        if (closed) {
            throw Status.UNAVAILABLE.withDescription("The " + name + " gRPC channel is closed.").asRuntimeException();
        }
        URI instance = instances.pick(Set.of());
        return new Call<>(channel(instance).newCall(method, withDeadline(options)), method, instance);
    }

    /** The stub's deadline or {@code deadline}, cut to what's left of the rpc being handled. */
    private CallOptions withDeadline(CallOptions options) {
        Deadline own = options.getDeadline() != null ? options.getDeadline()
            : Deadline.after(deadline.toNanos(), TimeUnit.NANOSECONDS);
        Optional<Instant> incoming = GrpcContext.current().flatMap(GrpcContext::deadline);
        if (incoming.isPresent()) {
            long left = Math.max(0, Duration.between(Instant.now(), incoming.get()).toNanos());
            own = own.minimum(Deadline.after(left, TimeUnit.NANOSECONDS));
        }
        return options.withDeadline(own);
    }

    private ManagedChannel channel(URI instance) {
        return channels.computeIfAbsent(instance, uri -> {
            boolean tls = "https".equals(uri.getScheme());
            int port = uri.getPort() > 0 ? uri.getPort() : tls ? 443 : 80;
            OkHttpChannelBuilder builder = OkHttpChannelBuilder.forAddress(uri.getHost(), port);
            return (tls ? builder.useTransportSecurity() : builder.usePlaintext()).build();
        });
    }

    /** Closes the connections; calls made afterwards fail with {@code UNAVAILABLE}. */
    @Override
    public void close() {
        closed = true;
        channels.values().forEach(ManagedChannel::shutdown);
        for (ManagedChannel channel : channels.values()) {
            try {
                if (!channel.awaitTermination(2, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /** One call: adds the metadata and token, and records how it ended. */
    private final class Call<Q, R> extends ForwardingClientCall.SimpleForwardingClientCall<Q, R> {

        private final MethodDescriptor<Q, R> method;
        private final URI instance;

        Call(ClientCall<Q, R> delegate, MethodDescriptor<Q, R> method, URI instance) {
            super(delegate);
            this.method = method;
            this.instance = instance;
        }

        @Override
        public void start(Listener<R> listener, Metadata metadata) {
            headers.forEach((key, value) -> metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value));
            String bearer = token;
            if (tokens != null) {
                try {
                    bearer = tokens.token();
                } catch (RuntimeException e) {
                    throw Status.UNAUTHENTICATED.withDescription("Couldn't get a token for the " + name + " gRPC client: "
                        + e.getMessage()).withCause(e).asRuntimeException();
                }
            }
            if (bearer != null) {
                metadata.put(AUTHORIZATION, "Bearer " + bearer);
            }
            // The trace goes on in metadata; the service continues it as a route does (ADR 0076).
            dev.blackmarlin.core.tracing.TraceContext.current().ifPresent(trace -> {
                metadata.put(TRACEPARENT, trace.traceparent());
                if (trace.traceState() != null) {
                    metadata.put(TRACESTATE, trace.traceState());
                }
            });
            String sent = bearer;
            long started = System.nanoTime();
            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                @Override
                public void onClose(Status status, Metadata trailers) {
                    ended(status, sent, System.nanoTime() - started);
                    super.onClose(status, trailers);
                }
            }, metadata);
        }

        private void ended(Status status, String sent, long nanos) {
            if (status.getCode() == Status.Code.UNAVAILABLE) {
                instances.eject(instance);
            }
            if (status.getCode() == Status.Code.UNAUTHENTICATED && tokens != null && sent != null) {
                // The next call fetches a fresh token; this one isn't repeated.
                tokens.invalidate(sent);
            }
            if (metrics != null) {
                String rpc = method.getFullMethodName();
                metrics.counter("grpc.client.calls", "gRPC calls made, by client, method and status", "client", name,
                    "method", rpc, "status", status.getCode().name()).increment();
                metrics.timer("grpc.client.duration", "How long gRPC calls took", "client", name, "method", rpc)
                    .recordNanos(nanos);
            }
        }
    }

    public static final class Builder {

        private String name = "grpc";
        private Instances instances;
        private Duration deadline = DEFAULT_DEADLINE;
        private String token;
        private OAuth2Tokens tokens;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private Metrics metrics;

        private Builder() {
        }

        /** Reads {@code marlin.grpc.clients.<name>.*}; see {@link GrpcChannel}. */
        public Builder fromConfig(Config config, String name) {
            this.name = name;
            String p = "marlin.grpc.clients." + name + ".";
            Optional<String> url = config.get(p + "url").filter(v -> !v.isBlank());
            Optional<String> service = config.get(p + "service").filter(v -> !v.isBlank());
            List<String> urls = config.getList(p + "urls");
            int given = (url.isPresent() ? 1 : 0) + (service.isPresent() ? 1 : 0) + (urls.isEmpty() ? 0 : 1);
            if (given == 0) {
                throw new ConfigException("The " + name + " gRPC client has no address. Set " + p + "url in application.yml,"
                    + " such as `url: ${" + env(name) + ":http://localhost:9090}`, or " + p + "service to call a service by name.");
            }
            if (given > 1) {
                throw new ConfigException("The " + name + " gRPC client has more than one of " + p + "url, " + p + "service and "
                    + p + "urls. Keep one: url for one address, urls for instances you list, service for a name looked up.");
            }
            Duration ejectFor = config.getDuration("marlin.discovery.eject-for", Instances.EJECT_FOR);
            if (url.isPresent()) {
                instances = Instances.fixed(name, Instances.urls(List.of(url.get()), p + "url"), ejectFor);
            } else if (service.isPresent()) {
                instances = Instances.fromConfig(config, name, service.get().strip());
            } else {
                instances = Instances.fixed(name, Instances.urls(urls, p + "urls"), ejectFor);
            }
            deadline = config.getDuration(p + "deadline", deadline);
            token = config.get(p + "token").filter(v -> !v.isBlank()).orElse(null);
            tokens = OAuth2Tokens.fromConfig(config, "marlin.grpc.clients.", name).orElse(null);
            if (tokens != null && token != null) {
                throw new ConfigException("The " + name + " gRPC client has both " + p + "oauth2 and " + p + "token. Keep one:"
                    + " oauth2 fetches tokens itself.");
            }
            String headerPrefix = p + "headers.";
            for (String key : config.sources().keySet()) {
                if (key.startsWith(headerPrefix)) {
                    config.get(key).ifPresent(value -> header(key.substring(headerPrefix.length()), value));
                }
            }
            return this;
        }

        /** One address, such as {@code http://localhost:9090}. */
        public Builder url(String url) {
            this.instances = Instances.fixed(name, Instances.urls(List.of(url), "the gRPC client's url"), Instances.EJECT_FOR);
            return this;
        }

        /** The instances {@code resolver} gives for {@code service}. */
        public Builder service(String service, ServiceResolver resolver) {
            this.instances = Instances.resolved(service, resolver);
            return this;
        }

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder deadline(Duration deadline) {
            this.deadline = deadline;
            return this;
        }

        public Builder bearer(String token) {
            this.token = token;
            return this;
        }

        public Builder oauth2(OAuth2Tokens tokens) {
            this.tokens = tokens;
            return this;
        }

        /** Metadata sent with every call. Keys are lower case; binary ({@code -bin}) keys aren't supported here. */
        public Builder header(String key, String value) {
            String lower = key.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                throw new ConfigException("The " + name + " gRPC client's header " + key + " is a binary (-bin) key, which"
                    + " settings can't carry. Send it from an interceptor on the stub instead.");
            }
            headers.put(lower, value);
            return this;
        }

        public Builder metrics(Metrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public GrpcChannel build() {
            if (instances == null) {
                throw new IllegalStateException("The " + name + " gRPC channel has no address. Call url(...) or service(...),"
                    + " or fromConfig(config, name).");
            }
            return new GrpcChannel(this);
        }

        private static String env(String name) {
            return name.toUpperCase(java.util.Locale.ROOT).replace('-', '_') + "_GRPC_URL";
        }
    }
}
