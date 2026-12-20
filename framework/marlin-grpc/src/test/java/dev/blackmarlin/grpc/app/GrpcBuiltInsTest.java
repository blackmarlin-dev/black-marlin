package dev.blackmarlin.grpc.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.StreamObserver;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The health service, reflection, the message size limit and the Dev UI's list of rpcs. */
class GrpcBuiltInsTest {

    private static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.builder(AppModule.class)
            .property("marlin.dev.enabled", "true")
            .property("marlin.grpc.max-message-size", "1KB")
            .start();
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void theHealthServiceAnswersForTheAppAndEachService() {
        HealthGrpc.HealthBlockingStub health = app.grpc(HealthGrpc::newBlockingStub);
        for (String service : List.of("", "marlin.test.Greeter")) {
            HealthCheckResponse response = health.check(HealthCheckRequest.newBuilder().setService(service).build());
            assertEquals(HealthCheckResponse.ServingStatus.SERVING, response.getStatus(), "'" + service + "'");
        }
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
            () -> health.check(HealthCheckRequest.newBuilder().setService("marlin.test.Nobody").build()));
        assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
    }

    @Test
    void watchingHealthSendsTheStatusFirst() {
        Iterator<HealthCheckResponse> watch = app.grpc(c -> HealthGrpc.newBlockingStub(c).withDeadlineAfter(2, TimeUnit.SECONDS))
            .watch(HealthCheckRequest.newBuilder().setService("marlin.test.Greeter").build());
        assertEquals(HealthCheckResponse.ServingStatus.SERVING, watch.next().getStatus());
        Iterator<HealthCheckResponse> unknown = app.grpc(c -> HealthGrpc.newBlockingStub(c).withDeadlineAfter(2, TimeUnit.SECONDS))
            .watch(HealthCheckRequest.newBuilder().setService("marlin.test.Nobody").build());
        assertEquals(HealthCheckResponse.ServingStatus.SERVICE_UNKNOWN, unknown.next().getStatus());
    }

    @Test
    void reflectionListsTheServicesAndTheirSchemasInDev() throws Exception {
        ServerReflectionResponse list = reflect(ServerReflectionRequest.newBuilder().setListServices("").build());
        List<String> names = list.getListServicesResponse().getServiceList().stream().map(s -> s.getName()).toList();
        assertTrue(names.contains("marlin.test.Greeter"), names.toString());

        ServerReflectionResponse file = reflect(ServerReflectionRequest.newBuilder()
            .setFileContainingSymbol("marlin.test.Greeter").build());
        assertTrue(file.getFileDescriptorResponse().getFileDescriptorProtoCount() > 0, file.toString());
    }

    @Test
    void aMessageOverTheSizeLimitIsRefused() {
        GreeterGrpc.GreeterBlockingStub greeter = app.grpc(GreeterGrpc::newBlockingStub);
        assertEquals("Hello Ada", greeter.sayHello(HelloRequest.newBuilder().setName("Ada").build()).getMessage());
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
            () -> greeter.sayHello(HelloRequest.newBuilder().setName("x".repeat(4096)).build()));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, e.getStatus().getCode(), e.getStatus().toString());
        assertTrue(e.getStatus().getDescription().contains("raise marlin.grpc.max-message-size"), e.getStatus().toString());
    }

    @Test
    void theDevUiListsTheRpcs() {
        TestResponse response = app.client().get("/_marlin/api/grpc");
        assertEquals(200, response.status(), response.body());
        assertTrue(response.body().contains("\"method\":\"marlin.test.Greeter/SayHello\""), response.body());
        assertTrue(response.body().contains("\"kind\":\"CLIENT_STREAMING\""), response.body());
    }

    private static ServerReflectionResponse reflect(ServerReflectionRequest request) throws Exception {
        CompletableFuture<ServerReflectionResponse> answer = new CompletableFuture<>();
        StreamObserver<ServerReflectionRequest> requests = app.grpc(ServerReflectionGrpc::newStub)
            .serverReflectionInfo(new StreamObserver<>() {
                @Override
                public void onNext(ServerReflectionResponse value) {
                    answer.complete(value);
                }

                @Override
                public void onError(Throwable t) {
                    answer.completeExceptionally(t);
                }

                @Override
                public void onCompleted() {
                }
            });
        requests.onNext(request);
        ServerReflectionResponse response = answer.get(5, TimeUnit.SECONDS);
        requests.onCompleted();
        return response;
    }
}
