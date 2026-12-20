package dev.blackmarlin.grpc.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.rpc.BadRequest;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.grpc.app.proto.Summary;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestUser;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Every kind of rpc, access rules, errors and deadlines, over HTTP/2 on the app's port. */
class GrpcAppTest {

    private static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.start(AppModule.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static HelloRequest named(String name) {
        return HelloRequest.newBuilder().setName(name).build();
    }

    @Test
    void aMethodTheAppDoesntServeIsUnimplemented() {
        io.grpc.Channel channel = app.grpc(c -> c);
        for (String method : List.of("marlin.test.Greeter/Nope", "marlin.test.Nobody/SayHello")) {
            var descriptor = GreeterGrpc.getSayHelloMethod().toBuilder().setFullMethodName(method).build();
            StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> io.grpc.stub.ClientCalls.blockingUnaryCall(channel, descriptor, io.grpc.CallOptions.DEFAULT, named("Ada")));
            assertEquals(Status.Code.UNIMPLEMENTED, e.getStatus().getCode(), method + ": " + e.getStatus());
        }
    }

    @Test
    void reflectionIsOffOutsideDev() {
        var call = app.grpc(io.grpc.reflection.v1.ServerReflectionGrpc::newBlockingV2Stub).serverReflectionInfo();
        io.grpc.StatusException e = assertThrows(io.grpc.StatusException.class, () -> {
            call.write(io.grpc.reflection.v1.ServerReflectionRequest.newBuilder().setListServices("").build());
            call.read();
        });
        assertEquals(Status.Code.UNIMPLEMENTED, e.getStatus().getCode(), e.getStatus().toString());
    }

    @Test
    void aUnaryRpcIsServedOnTheAppsPortBesideHttp() {
        GreeterGrpc.GreeterBlockingStub greeter = app.grpc(GreeterGrpc::newBlockingStub);
        assertEquals("Hello Ada", greeter.sayHello(named("Ada")).getMessage());
        assertEquals(200, app.client().get("/health/live").status(), "HTTP routes still answer on the same port");
    }

    @Test
    void aServerStreamingRpcSendsEveryReply() {
        List<String> got = new ArrayList<>();
        app.grpc(GreeterGrpc::newBlockingStub).listGreetings(named("Ada").toBuilder().setCount(3).build())
            .forEachRemaining(r -> got.add(r.getMessage()));
        assertEquals(List.of("Hello Ada #1", "Hello Ada #2", "Hello Ada #3"), got);
    }

    @Test
    void aClientStreamingRpcReadsEveryRequest() throws Exception {
        CompletableFuture<Summary> done = new CompletableFuture<>();
        StreamObserver<HelloRequest> requests = app.grpc(GreeterGrpc::newStub).record(observer(done));
        for (String name : List.of("Ada", "Grace", "Linus")) {
            requests.onNext(named(name));
        }
        requests.onCompleted();
        Summary summary = done.get(10, TimeUnit.SECONDS);
        assertEquals(3, summary.getCount());
        assertEquals("Ada,Grace,Linus", summary.getNames());
    }

    @Test
    void aBidiRpcAnswersEachRequest() throws Exception {
        List<String> got = new ArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        StreamObserver<HelloRequest> requests = app.grpc(GreeterGrpc::newStub).chat(new StreamObserver<>() {
            @Override
            public void onNext(HelloReply value) {
                synchronized (got) {
                    got.add(value.getMessage());
                }
            }

            @Override
            public void onError(Throwable t) {
                done.completeExceptionally(t);
            }

            @Override
            public void onCompleted() {
                done.complete(null);
            }
        });
        requests.onNext(named("Ada"));
        requests.onNext(named("Grace"));
        requests.onCompleted();
        done.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("Hello Ada", "Hello Grace"), got);
    }

    @Test
    void accessRulesApplyAsForRoutes() {
        StatusRuntimeException anonymous = assertThrows(StatusRuntimeException.class,
            () -> app.grpc(GreeterGrpc::newBlockingStub).secret(named("x")));
        assertEquals(Status.Code.UNAUTHENTICATED, anonymous.getStatus().getCode());
        assertTrue(anonymous.getStatus().getDescription().startsWith("Sign in first"), anonymous.getStatus().getDescription());

        StatusRuntimeException noRole = assertThrows(StatusRuntimeException.class,
            () -> app.grpcAs(TestUser.of("ada"), GreeterGrpc::newBlockingStub).secret(named("x")));
        assertEquals(Status.Code.PERMISSION_DENIED, noRole.getStatus().getCode());

        assertEquals("the secret", app.grpcAs(TestUser.of("ada").roles("ADMIN"), GreeterGrpc::newBlockingStub)
            .secret(named("x")).getMessage());
    }

    @Test
    void aRuleReadsTheRequestMessage() {
        var asAda = app.grpcAs(TestUser.of("ada"), GreeterGrpc::newBlockingStub);
        assertEquals("yours, ada", asAda.mine(named("ada")).getMessage());
        StatusRuntimeException other = assertThrows(StatusRuntimeException.class, () -> asAda.mine(named("grace")));
        assertEquals(Status.Code.PERMISSION_DENIED, other.getStatus().getCode());
        assertEquals("This route needs rule OwnName.", other.getStatus().getDescription());
    }

    @Test
    void exceptionsMapToStatuses() {
        var greeter = app.grpc(GreeterGrpc::newBlockingStub);
        StatusRuntimeException missing = assertThrows(StatusRuntimeException.class, () -> greeter.fail(named("missing")));
        assertEquals(Status.Code.NOT_FOUND, missing.getStatus().getCode());
        assertEquals("No greeting for missing.", missing.getStatus().getDescription());

        StatusRuntimeException invalid = assertThrows(StatusRuntimeException.class, () -> greeter.fail(named("invalid")));
        assertEquals(Status.Code.INVALID_ARGUMENT, invalid.getStatus().getCode());
        com.google.rpc.Status rich = StatusProto.fromThrowable(invalid);
        assertEquals(1, rich.getDetailsCount(), "the field errors travel as google.rpc.BadRequest");
        BadRequest details;
        try {
            details = rich.getDetails(0).unpack(BadRequest.class);
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
        assertEquals("name", details.getFieldViolations(0).getField());
        assertEquals("must not be 'invalid'", details.getFieldViolations(0).getDescription());

        StatusRuntimeException exists = assertThrows(StatusRuntimeException.class, () -> greeter.fail(named("exists")));
        assertEquals(Status.Code.ALREADY_EXISTS, exists.getStatus().getCode());

        StatusRuntimeException boom = assertThrows(StatusRuntimeException.class, () -> greeter.fail(named("boom")));
        assertEquals(Status.Code.INTERNAL, boom.getStatus().getCode());
        assertEquals("java.lang.IllegalStateException: boom", boom.getStatus().getDescription(),
            "the detail shows in the test profile");
    }

    @Test
    void aPassedDeadlineEndsTheCallAndInterruptsTheHandler() throws Exception {
        long started = System.nanoTime();
        StatusRuntimeException late = assertThrows(StatusRuntimeException.class,
            () -> app.grpc(GreeterGrpc::newBlockingStub).withDeadlineAfter(300, TimeUnit.MILLISECONDS).slow(named("x")));
        assertEquals(Status.Code.DEADLINE_EXCEEDED, late.getStatus().getCode());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "the client didn't wait for the handler");
        assertTrue(app.get(Greetings.class).interrupted.await(5, TimeUnit.SECONDS), "the handler's thread was interrupted");
    }

    @Test
    void callsAreCountedByMethodAndStatus() {
        app.grpc(GreeterGrpc::newBlockingStub).sayHello(named("Counted"));
        long calls = app.app().metrics().counter("grpc.server.calls", "", "method", "marlin.test.Greeter/SayHello", "status", "OK")
            .count();
        assertTrue(calls >= 1, "calls counted: " + calls);
    }

    private static <T> StreamObserver<T> observer(CompletableFuture<T> done) {
        return new StreamObserver<>() {
            @Override
            public void onNext(T value) {
                done.complete(value);
            }

            @Override
            public void onError(Throwable t) {
                done.completeExceptionally(t);
            }

            @Override
            public void onCompleted() {
            }
        };
    }
}
