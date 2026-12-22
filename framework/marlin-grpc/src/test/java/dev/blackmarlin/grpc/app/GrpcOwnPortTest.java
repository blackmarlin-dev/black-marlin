package dev.blackmarlin.grpc.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.testing.TestApp;
import io.grpc.ManagedChannel;
import io.grpc.okhttp.OkHttpChannelBuilder;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** gRPC on {@code marlin.grpc.port}: HTTP/2 alone there, so silent connections close (ADR 0044). */
class GrpcOwnPortTest {

    @Test
    void rpcsAreServedOnTheirOwnPortWhereSilentConnectionsClose() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        try (TestApp app = TestApp.builder(AppModule.class)
                .property("marlin.grpc.port", String.valueOf(port))
                .property("marlin.server.idle-timeout", "1s")
                .start()) {
            ManagedChannel channel = OkHttpChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
            try {
                String reply = GreeterGrpc.newBlockingStub(channel).sayHello(HelloRequest.newBuilder().setName("Ada").build()).getMessage();
                assertEquals("Hello Ada", reply);
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            assertEquals(200, app.client().get("/health/live").status(), "HTTP stays on the app's port");

            try (Socket silent = new Socket("127.0.0.1", port)) {
                silent.setSoTimeout(8000);
                long start = System.nanoTime();
                InputStream in = silent.getInputStream();
                int read;
                try {
                    while ((read = in.read()) >= 0) {
                        // An HTTP/2 server may send its settings before closing.
                    }
                } catch (java.io.IOException reset) {
                    read = -1;
                }
                long millis = (System.nanoTime() - start) / 1_000_000;
                assertEquals(-1, read);
                assertTrue(millis < 6000, "a connection that sends nothing closes near idle-timeout (1s), took " + millis + "ms");
            }
        }
    }
}
