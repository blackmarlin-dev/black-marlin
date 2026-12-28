package dev.blackmarlin.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.testing.StubGrpc;
import dev.blackmarlin.testing.StubServer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** GrpcChannel on its own: settings, deadlines, instances and tokens. */
class GrpcChannelTest {

    private static final HelloRequest ADA = HelloRequest.newBuilder().setName("Ada").build();

    private static Config config(String... args) {
        return Config.load(Path.of("build", "no-config"), args, Map.of(), GrpcChannelTest.class.getClassLoader());
    }

    private static String closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }
    }

    @Test
    void aStubsDeadlineIsTheChannelsWhenItSetsNone() {
        try (StubGrpc stub = StubGrpc.start(new FakeGreeter("stub"));
             GrpcChannel channel = GrpcChannel.builder().url(stub.url()).deadline(Duration.ofMillis(200)).build()) {
            long started = System.nanoTime();
            StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> GreeterGrpc.newBlockingStub(channel).slow(ADA));
            assertEquals(Status.Code.DEADLINE_EXCEEDED, e.getStatus().getCode());
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2));
        }
    }

    @Test
    void insideAnRpcACallGetsWhatsLeftOfItsDeadline() throws Exception {
        try (StubGrpc stub = StubGrpc.start(new FakeGreeter("stub"));
             GrpcChannel channel = GrpcChannel.builder().url(stub.url()).build()) {
            GrpcContext handling = new GrpcContext("marlin.test.Relay/Forward", Map.of(),
                Optional.of(Instant.now().plusMillis(300)), Optional.empty());
            long started = System.nanoTime();
            StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> ScopedValue.where(GrpcContext.CURRENT, handling)
                .call(() -> GreeterGrpc.newBlockingStub(channel).slow(ADA)));
            assertEquals(Status.Code.DEADLINE_EXCEEDED, e.getStatus().getCode());
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2), "not the channel's 10s");
        }
    }

    @Test
    void anInstanceThatIsDownIsSkippedAfterItFails() throws Exception {
        try (StubGrpc alive = StubGrpc.start(new FakeGreeter("alive"));
             GrpcChannel channel = GrpcChannel.builder().fromConfig(config(
                 "--marlin.grpc.clients.greeter.urls=" + closedPort() + "," + alive.url()), "greeter").build()) {
            int failures = 0;
            for (int i = 0; i < 6; i++) {
                try {
                    assertEquals("alive says hello to Ada", GreeterGrpc.newBlockingStub(channel).sayHello(ADA).getMessage());
                } catch (StatusRuntimeException e) {
                    assertEquals(Status.Code.UNAVAILABLE, e.getStatus().getCode());
                    failures++;
                }
            }
            assertEquals(1, failures, "the dead instance fails once, then is skipped");
        }
    }

    @Test
    void oauth2TokensAreFetchedAndSent() {
        try (StubServer identity = StubServer.start(); StubGrpc stub = StubGrpc.start(new FakeGreeter("stub"))) {
            identity.on("POST", "/token").reply(200, Map.of("access_token", "from-idp", "token_type", "Bearer", "expires_in", 3600));
            try (GrpcChannel channel = GrpcChannel.builder().fromConfig(config(
                "--marlin.grpc.clients.greeter.url=" + stub.url(),
                "--marlin.grpc.clients.greeter.oauth2.client-id=orders",
                "--marlin.grpc.clients.greeter.oauth2.client-secret=s3cret",
                "--marlin.grpc.clients.greeter.oauth2.token-uri=" + identity.url() + "/token"), "greeter").build()) {
                GreeterGrpc.newBlockingStub(channel).sayHello(ADA);
                assertEquals("Bearer from-idp", stub.lastCall().header("authorization").orElseThrow());
            }
        }
    }

    @Test
    void settingsThatDontSayWhereFailNamingTheFix() {
        ConfigException none = assertThrows(ConfigException.class, () -> GrpcChannel.builder().fromConfig(config(), "billing"));
        assertTrue(none.getMessage().contains("Set marlin.grpc.clients.billing.url in application.yml, such as"
            + " `url: ${BILLING_GRPC_URL:http://localhost:9090}`"), none.getMessage());
        ConfigException both = assertThrows(ConfigException.class, () -> GrpcChannel.builder().fromConfig(config(
            "--marlin.grpc.clients.billing.url=http://localhost:9090", "--marlin.grpc.clients.billing.service=billing"), "billing"));
        assertTrue(both.getMessage().contains("Keep one"), both.getMessage());
        ConfigException binary = assertThrows(ConfigException.class, () -> GrpcChannel.builder().header("trace-bin", "x"));
        assertTrue(binary.getMessage().contains("binary (-bin) key"), binary.getMessage());
    }

    @Test
    void aClosedChannelRefusesCalls() {
        GrpcChannel channel = GrpcChannel.builder().url("http://127.0.0.1:1").build();
        channel.close();
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> GreeterGrpc.newBlockingStub(channel).sayHello(ADA));
        assertEquals(Status.Code.UNAVAILABLE, e.getStatus().getCode());
    }

    @Test
    void callsCarryTheTraceTheyRunIn() throws Exception {
        dev.blackmarlin.core.tracing.TraceContext trace = dev.blackmarlin.core.tracing.TraceContext.continued(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", "vendor=x").orElseThrow();
        try (StubGrpc stub = StubGrpc.start(new FakeGreeter("stub"));
             GrpcChannel channel = GrpcChannel.builder().url(stub.url()).build()) {
            dev.blackmarlin.core.tracing.TraceContext.runIn(trace,
                () -> GreeterGrpc.newBlockingStub(channel).sayHello(ADA));
            assertEquals(trace.traceparent(), stub.lastCall().header("traceparent").orElseThrow());
            assertEquals("vendor=x", stub.lastCall().header("tracestate").orElseThrow());
        }
    }
}
