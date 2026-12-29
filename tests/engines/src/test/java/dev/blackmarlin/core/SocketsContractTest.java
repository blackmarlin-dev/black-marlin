package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.sockets.CloseReason;
import dev.blackmarlin.sockets.SocketEndpoint;
import dev.blackmarlin.sockets.SocketEndpoints;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * WebSockets on each engine (ADR 0069): Helidon upgrades, answers a plain GET with 426, and closes
 * with the codes Marlin promises; the JDK engine, which has no WebSockets, refuses to start.
 */
class SocketsContractTest {

    private final HttpClient http = HttpClient.newHttpClient();

    private static MarlinApp app(String engine, List<CloseReason> closed, String... args) {
        List<String> all = new ArrayList<>(List.of("--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=" + engine));
        all.addAll(List.of(args));
        MarlinApp app = new MarlinApp(Config.load(Path.of("."), all.toArray(String[]::new), Map.of(),
            SocketsContractTest.class.getClassLoader()));
        SocketEndpoints.of(app.container()).add(SocketEndpoint.at("/echo", "contract.Echo")
            .onText((session, text) -> session.sendText(text))
            .onClose((session, reason) -> closed.add(reason)));
        return app;
    }

    @Test
    void helidonUpgradesEchoesAndClosesWithTheCodesMarlinPromises() throws Exception {
        List<CloseReason> closed = new CopyOnWriteArrayList<>();
        RunningApp running = app("helidon", closed, "--marlin.sockets.max-message-size=16").listen();
        try {
            String base = "127.0.0.1:" + running.port();
            Received received = new Received();
            WebSocket socket = http.newWebSocketBuilder().buildAsync(URI.create("ws://" + base + "/echo"), received).join();
            socket.sendText("hello", true).join();
            assertEquals("hello", received.text.get(5, TimeUnit.SECONDS));
            socket.sendText("x".repeat(17), true).join();
            assertEquals(CloseReason.TOO_LARGE, received.close.get(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (closed.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(CloseReason.TOO_LARGE, closed.getFirst().code(), "@OnClose heard the same code");

            HttpResponse<String> plain = http.send(HttpRequest.newBuilder(URI.create("http://" + base + "/echo")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(426, plain.statusCode());
            assertEquals("websocket", plain.headers().firstValue("Upgrade").orElse(null));
        } finally {
            running.stop();
        }
    }

    @Test
    void theJdkEngineRefusesToStartAnAppWithSockets() {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> app("jdk", List.of()).listen());
        assertTrue(refused.getMessage().contains("WebSockets run on the Helidon engine, which marlin-sockets brings: remove"
            + " marlin.server.engine: jdk from the configuration."), refused.getMessage());
    }

    /** The first text message and the close code. */
    private static final class Received implements WebSocket.Listener {
        final CompletableFuture<String> text = new CompletableFuture<>();
        final CompletableFuture<Integer> close = new CompletableFuture<>();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.complete(data.toString());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            close.complete(statusCode);
            return null;
        }
    }
}
