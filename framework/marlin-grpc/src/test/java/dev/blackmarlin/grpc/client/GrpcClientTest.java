package dev.blackmarlin.grpc.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.grpc.FakeGreeter;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.grpc.client.proto.RelayGrpc;
import dev.blackmarlin.testing.StubGrpc;
import dev.blackmarlin.testing.TestApp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A @GrpcClient provider calling a stand-in service, from inside an rpc the app serves. */
class GrpcClientTest {

    private static StubGrpc upstream;
    private static TestApp app;

    @BeforeAll
    static void start() {
        upstream = StubGrpc.start(new FakeGreeter("upstream"));
        app = TestApp.builder(ClientModule.class)
            .property("marlin.grpc.clients.upstream.url", upstream.url())
            .property("marlin.grpc.clients.upstream.token", "t0k3n")
            .property("marlin.grpc.clients.upstream.headers.x-team", "orders")
            .start();
    }

    @AfterAll
    static void stop() {
        app.close();
        upstream.close();
    }

    @Test
    void theClientCallsTheServiceInItsSettingsWithItsTokenAndHeaders() {
        String reply = app.grpc(RelayGrpc::newBlockingStub).forward(HelloRequest.newBuilder().setName("Ada").build()).getMessage();
        assertEquals("relayed: upstream says hello to Ada", reply);
        StubGrpc.Call call = upstream.lastCall();
        assertEquals("marlin.test.Greeter/SayHello", call.method());
        assertEquals("Bearer t0k3n", call.header("authorization").orElseThrow());
        assertEquals("orders", call.header("x-team").orElseThrow());
        long calls = app.app().metrics().counter("grpc.client.calls", "", "client", "upstream", "method",
            "marlin.test.Greeter/SayHello", "status", "OK").count();
        assertTrue(calls >= 1, "grpc.client.calls counts the call");
    }

    @Test
    void theCallersDeadlineCarriesOnToTheUpstreamCall() {
        long started = System.nanoTime();
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> app.grpc(RelayGrpc::newBlockingStub)
            .withDeadlineAfter(400, TimeUnit.MILLISECONDS)
            .forward(HelloRequest.newBuilder().setName("Ada").setCount(1).build()));
        assertEquals(Status.Code.DEADLINE_EXCEEDED, e.getStatus().getCode());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2), "the upstream call didn't wait 3s");
    }
}
