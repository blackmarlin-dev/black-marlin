package dev.blackmarlin.grpc.chain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.grpc.GrpcContext;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.testing.TestApp;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Guards and interceptors on a gRPC service, and global interceptors by kind (ADR 0050). */
class GrpcChainTest {

    private static final List<String> SEEN = new CopyOnWriteArrayList<>();
    private static final AtomicInteger HTTP_ONLY = new AtomicInteger();
    private static TestApp app;

    /** What a global gRPC interceptor sees of each call. */
    static final class Recorder implements Interceptor {
        @Override
        public Object intercept(Invocation invocation) throws Exception {
            String route;
            try {
                route = invocation.route().toString();
            } catch (IllegalStateException e) {
                route = e.getMessage();
            }
            SEEN.add(invocation.type() + " " + invocation.handler() + " "
                + invocation.details(GrpcContext.class).map(GrpcContext::method).orElse("-") + " | " + route);
            return invocation.proceed();
        }
    }

    @BeforeAll
    static void start() {
        MarlinApp marlin = Marlin.create(ChainModule.class, "--profile=test", "--marlin.dev.enabled=true");
        marlin.useInterceptor(new Recorder(), Invocation.Type.GRPC);
        marlin.useInterceptor(invocation -> {
            HTTP_ONLY.incrementAndGet();
            return invocation.proceed();
        });
        app = TestApp.start(marlin);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static GreeterGrpc.GreeterBlockingStub greeter(String... headers) {
        Metadata metadata = new Metadata();
        for (String header : headers) {
            metadata.put(Metadata.Key.of(header, Metadata.ASCII_STRING_MARSHALLER), "yes");
        }
        return app.grpc(c -> GreeterGrpc.newBlockingStub(c).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata)));
    }

    private static HelloRequest named(String name) {
        return HelloRequest.newBuilder().setName(name).build();
    }

    @Test
    void aGuardThatSaysNoIsPermissionDeniedBeforeAnyInterceptorRuns() {
        int before = SEEN.size();
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> greeter("x-closed").sayHello(named("Ada")));
        assertEquals(Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
        assertEquals("Access denied by OpenHours.", e.getStatus().getDescription());
        assertEquals(before, SEEN.size(), "interceptors run after guards");
        assertEquals("Hello Ada", greeter().sayHello(named("Ada")).getMessage());
    }

    @Test
    void aGuardThatAsksForSignInIsUnauthenticated() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> greeter("x-nobody").sayHello(named("Ada")));
        assertEquals(Status.Code.UNAUTHENTICATED, e.getStatus().getCode());
    }

    @Test
    void anInterceptorCanReplaceAUnaryReply() {
        assertEquals("HELLO ADA", greeter("x-shout").sayHello(named("Ada")).getMessage());
        assertEquals("YOURS", greeter("x-shout").mine(named("Ada")).getMessage(), "the class's interceptor is on every rpc");
    }

    @Test
    void aReplyOfAnotherTypeFailsTheCallWithInternal() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> greeter("x-wrong").mine(named("Ada")));
        assertEquals(Status.Code.INTERNAL, e.getStatus().getCode());
        assertTrue(e.getStatus().getDescription().contains("dev.blackmarlin.grpc.chain.Shout returned a java.lang.String for"
            + " marlin.test.Greeter/Mine, which replies with " + HelloReply.class.getName()), e.getStatus().toString());
    }

    @Test
    void aStreamingCallRunsInsideTheInterceptorsAndKeepsItsReplies() {
        List<String> got = new ArrayList<>();
        greeter("x-shout").listGreetings(named("Ada").toBuilder().setCount(3).build())
            .forEachRemaining(r -> got.add(r.getMessage()));
        assertEquals(List.of("Hello Ada #1", "Hello Ada #2", "Hello Ada #3"), got);
    }

    @Test
    void globalInterceptorsRunOnlyForTheKindsNamed() {
        greeter().slow(named("Ada"));
        String seen = SEEN.stream().filter(s -> s.contains("#slow")).findFirst().orElseThrow();
        assertTrue(seen.startsWith("GRPC dev.blackmarlin.grpc.chain.GuardedGreeter#slow marlin.test.Greeter/Slow | "), seen);
        assertTrue(seen.contains("invocation.route() is for HTTP routes, but dev.blackmarlin.grpc.chain.GuardedGreeter#slow is"
            + " handling a GRPC call. Check invocation.type()"), seen);
        assertEquals(0, HTTP_ONLY.get(), "app.useInterceptor(i) without kinds is for routes only");
    }

    @Test
    void theDevUiListsEachRpcsGuardsAndInterceptors() {
        String body = app.client().get("/_marlin/api/grpc").body();
        assertTrue(body.contains("\"method\":\"marlin.test.Greeter/SayHello\",\"kind\":\"UNARY\",\"source\":"
            + "\"dev.blackmarlin.grpc.chain.GuardedGreeter#sayHello\",\"public\":true,"
            + "\"guards\":[\"dev.blackmarlin.grpc.chain.OpenHours\"],"
            + "\"interceptors\":[\"dev.blackmarlin.grpc.chain.GrpcChainTest$Recorder\",\"dev.blackmarlin.grpc.chain.Shout\"]"), body);
        assertTrue(body.contains("\"interceptors\":[\"dev.blackmarlin.core.http.RateLimitInterceptor\","
            + "\"dev.blackmarlin.grpc.chain.GrpcChainTest$Recorder\",\"dev.blackmarlin.grpc.chain.Shout\"]"),
            "the rate limit is outermost: " + body);
    }

    @Test
    void aRateLimitOnAnRpcAnswersResourceExhausted() {
        greeter().secret(named("Ada"));
        greeter().secret(named("Ada"));
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> greeter().secret(named("Ada")));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, e.getStatus().getCode());
        assertTrue(e.getStatus().getDescription().startsWith("Too many requests: marlin.test.Greeter/Secret allows 2 per minute."
            + " Retry after "), e.getStatus().toString());
    }
}
