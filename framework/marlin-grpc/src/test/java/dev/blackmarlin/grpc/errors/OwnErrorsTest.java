package dev.blackmarlin.grpc.errors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.rpc.ErrorInfo;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The app's own exceptions answer the same over HTTP and gRPC (ADR 0051). */
class OwnErrorsTest {

    private static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.start(ErrorsModule.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static dev.blackmarlin.testing.TestClient traced() {
        return app.client().withHeader("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
    }

    @Test
    void anErrorStatusAnswersAProblemOnARoute() {
        TestResponse response = traced().get("/orders/42");
        assertEquals(404, response.status(), response.body());
        assertEquals("application/problem+json", response.header("Content-Type").orElse(""));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"Order not found\",\"status\":404,\"detail\":\"No order 42.\","
            + "\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\"}",
            response.body());
    }

    @Test
    void aMapperShapesTheProblem() {
        TestResponse response = traced().post("/orders/pay", "");
        assertEquals(402, response.status(), response.body());
        assertEquals("{\"type\":\"https://acme.dev/errors/declined\",\"title\":\"Payment declined\",\"status\":402,"
            + "\"detail\":\"The card was declined.\",\"retryAfter\":30,"
            + "\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\"}", response.body());
    }

    @Test
    void anErrorStatusAnswersItsCodeOnAnRpc() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
            () -> app.grpc(GreeterGrpc::newBlockingStub).sayHello(HelloRequest.newBuilder().setName("42").build()));
        assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
        assertEquals("No order 42.", e.getStatus().getDescription());
        ErrorInfo info = errorInfo(e);
        assertEquals("Order not found", info.getReason());
    }

    @Test
    void aMappersMembersAreErrorInfoOnAnRpc() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
            () -> app.grpc(GreeterGrpc::newBlockingStub).secret(HelloRequest.getDefaultInstance()));
        assertEquals(Status.Code.FAILED_PRECONDITION, e.getStatus().getCode(), "402 maps as other 4xx do");
        assertEquals("The card was declined.", e.getStatus().getDescription());
        ErrorInfo info = errorInfo(e);
        assertEquals("Payment declined", info.getReason());
        assertEquals("https://acme.dev/errors/declined", info.getDomain());
        assertEquals(Map.of("retryAfter", "30"), info.getMetadataMap());
    }

    @Test
    void anythingElseStillAnswersInternal() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
            () -> app.grpc(GreeterGrpc::newBlockingStub).fail(HelloRequest.getDefaultInstance()));
        assertEquals(Status.Code.INTERNAL, e.getStatus().getCode());
    }

    private static ErrorInfo errorInfo(StatusRuntimeException e) {
        com.google.rpc.Status rich = StatusProto.fromThrowable(e);
        try {
            return rich.getDetails(0).unpack(ErrorInfo.class);
        } catch (com.google.protobuf.InvalidProtocolBufferException x) {
            throw new AssertionError(x);
        }
    }
}
