package dev.blackmarlin.testing;

import io.grpc.BindableService;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.grpc.GrpcRouting;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A stand-in for another gRPC service, for testing code that calls it (ADR 0037). Serve a
 * hand-written implementation of the generated {@code ImplBase}, point the client at
 * {@link #url()}, then check what it was sent.
 *
 * <pre>{@code
 * class FakeBilling extends BillingGrpc.BillingImplBase {
 *     @Override
 *     public void charge(ChargeRequest request, StreamObserver<ChargeReply> replies) {
 *         replies.onNext(ChargeReply.newBuilder().setId("ch_1").build());
 *         replies.onCompleted();
 *     }
 * }
 *
 * try (StubGrpc billing = StubGrpc.start(new FakeBilling());
 *      TestApp app = TestApp.builder(AppModule.class).property("marlin.grpc.clients.billing.url", billing.url()).start()) {
 *     app.client().post("/orders", order).assertStatus(201);
 *     assertEquals("billing.Billing/Charge", billing.lastCall().method());
 * }
 * }</pre>
 *
 * Needs marlin-grpc, which brings the server.
 */
public final class StubGrpc implements AutoCloseable {

    private final WebServer server;
    private final List<Call> calls;

    private StubGrpc(WebServer server, List<Call> calls) {
        this.server = server;
        this.calls = calls;
    }

    /** Serves {@code services} on a free port of 127.0.0.1. */
    public static StubGrpc start(BindableService... services) {
        List<Call> calls = new CopyOnWriteArrayList<>();
        ServerInterceptor recorder = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                              ServerCallHandler<Q, R> next) {
                calls.add(new Call(call.getMethodDescriptor().getFullMethodName(), metadata(headers)));
                return next.startCall(call, headers);
            }
        };
        GrpcRouting.Builder routing = GrpcRouting.builder();
        for (BindableService service : services) {
            routing.service(ServerInterceptors.intercept(service, recorder));
        }
        WebServer server = WebServer.builder()
            .host(InetAddress.getLoopbackAddress().getHostAddress())
            .port(0)
            .addRouting(routing)
            .build()
            .start();
        return new StubGrpc(server, calls);
    }

    /** The address to give the client, such as {@code http://127.0.0.1:53124}. */
    public String url() {
        return "http://127.0.0.1:" + server.port();
    }

    /** The calls so far, oldest first. */
    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** The latest call. */
    public Call lastCall() {
        if (calls.isEmpty()) {
            throw new AssertionError("The stub hasn't been called. Check that the client's url is " + url() + ".");
        }
        return calls.getLast();
    }

    /** Forgets the calls so far. */
    public void reset() {
        calls.clear();
    }

    @Override
    public void close() {
        server.stop();
    }

    private static Map<String, List<String>> metadata(Metadata headers) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String key : headers.keys()) {
            if (!key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                Iterable<String> values = headers.getAll(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
                List<String> list = new ArrayList<>();
                if (values != null) {
                    values.forEach(list::add);
                }
                out.put(key.toLowerCase(Locale.ROOT), List.copyOf(list));
            }
        }
        return out;
    }

    /**
     * A call the stub received.
     *
     * @param method   the full method name, such as {@code billing.Billing/Charge}
     * @param metadata its metadata, by lower-case key; binary keys are left out
     */
    public record Call(String method, Map<String, List<String>> metadata) {

        public Call {
            metadata = Map.copyOf(metadata);
        }

        /** The first value of a metadata key, such as {@code authorization}. */
        public Optional<String> header(String key) {
            List<String> values = metadata.get(key.toLowerCase(Locale.ROOT));
            return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
        }
    }
}
