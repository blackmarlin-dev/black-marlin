package dev.blackmarlin.sockets.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.sockets.CloseReason;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestSocket;
import dev.blackmarlin.testing.TestUser;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Socket classes served by marlin-sockets on the Helidon engine (ADR 0069, phase 1). */
class SocketsTest {

    private static final TestUser ADA = TestUser.of("ada");
    private static final TestUser BOB = TestUser.of("bob");

    @Test
    void messagesGoToTheMethodForTheirTypeAndRoomsReachEveryMember() {
        try (TestApp app = TestApp.start(AppModule.class);
             TestSocket ada = app.client().as(ADA).socket("/chat?room=lobby");
             TestSocket bob = app.client().as(BOB).socket("/chat?room=lobby")) {
            assertEquals(Map.of("room", "lobby", "user", "ada"), ada.next("welcome").data());
            bob.next("welcome");
            ada.send("say", Map.of("text", "hello"));
            assertEquals(new Said("ada", "hello"), ada.next("said").data(Said.class));
            assertEquals(new Said("ada", "hello"), bob.next("said").data(Said.class));
        }
    }

    @Test
    void aFailedMessageIsAnsweredWithAnErrorAndTheConnectionStaysOpen() {
        try (TestApp app = TestApp.start(AppModule.class);
             TestSocket ada = app.client().as(ADA).socket("/chat?room=lobby")) {
            ada.next("welcome");

            ada.send("say", Map.of("text", " "));
            Map<?, ?> invalid = (Map<?, ?>) ada.next("error").data();
            assertEquals("say", invalid.get("replyTo"));
            assertEquals(400L, invalid.get("status"));
            assertEquals(List.of(Map.of("field", "text", "message", "must not be blank")), invalid.get("errors"));

            ada.send("shout", Map.of());
            assertEquals("/chat doesn't take shout messages. It takes say, kick, fail, conflict.",
                ((Map<?, ?>) ada.next("error").data()).get("message"));
            ada.sendText("not json");
            assertEquals(400L, ((Map<?, ?>) ada.next("error").data()).get("status"));
            ada.send("conflict", null);
            assertEquals(Map.of("replyTo", "conflict", "status", 409L, "message", "Already said"), ada.next("error").data());
            ada.send("fail", null);
            assertEquals(500L, ((Map<?, ?>) ada.next("error").data()).get("status"));

            ada.send("say", Map.of("text", "still here"));
            assertEquals("still here", ada.next("said").data(Said.class).text());
        }
    }

    @Test
    void aMessageWithItsOwnRuleIsCheckedOnEachMessage() {
        try (TestApp app = TestApp.start(AppModule.class);
             TestSocket bob = app.client().as(BOB).socket("/chat?room=lobby");
             TestSocket admin = app.client().as(TestUser.of("root").roles("ADMIN")).socket("/chat?room=staff")) {
            bob.next("welcome");
            admin.next("welcome");
            bob.send("kick", Map.of("who", "root"));
            Map<?, ?> denied = (Map<?, ?>) bob.next("error").data();
            assertEquals(403L, denied.get("status"));
            assertEquals("This route needs role ADMIN.", denied.get("message"));

            admin.send("kick", Map.of("who", "bob"));
            assertEquals(Map.of("by", "root"), bob.next("kicked").data(), "sockets.user reaches every connection of bob");
        }
    }

    @Test
    void aRefusedConnectionGetsTheReasonOverHttp() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            TestClient client = app.client();
            assertEquals(401, assertThrows(TestSocket.Rejected.class, () -> client.socket("/chat?room=lobby")).status());
            assertEquals(400, assertThrows(TestSocket.Rejected.class, () -> client.as(ADA).socket("/chat")).status());
            assertEquals(403, assertThrows(TestSocket.Rejected.class,
                () -> client.as(ADA).withHeader("Origin", "https://elsewhere.example").socket("/chat?room=lobby")).status());

            TestResponse plain = client.as(ADA).get("/chat?room=lobby");
            assertEquals(426, plain.status());
            assertEquals("websocket", plain.header("Upgrade").orElse(null));
            assertTrue(plain.body().contains("/chat is a WebSocket"), plain.body());
            assertTrue(plain.body().contains("\"title\":\"Upgrade Required\""), plain.body());
        }
    }

    @Test
    void theRefusalIsTheProblemARouteWouldAnswer() throws Exception {
        try (TestApp app = TestApp.start(AppModule.class)) {
            String answer = handshake(app.url(), "/chat?room=lobby", "", false);
            assertTrue(answer.startsWith("HTTP/1.1 401"), answer);
            assertTrue(answer.contains("application/problem+json"), answer);
            assertTrue(answer.contains("Sign in first"), answer);
        }
    }

    @Test
    void anOriginInTheCorsListMayConnectAndStarAllowsOnlyConnectionsWithoutCookies() {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.cors.origins", "https://app.example").start();
             TestSocket ada = app.client().as(ADA).withHeader("Origin", "https://app.example").socket("/chat?room=lobby")) {
            ada.next("welcome");
        }
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.cors.origins", "*").start()) {
            TestClient fromAnywhere = app.client().withHeader("Origin", "https://any.example");
            try (TestSocket echo = fromAnywhere.socket("/echo")) {
                echo.sendText("hi");
                assertEquals("hi", echo.next().text());
            }
            assertEquals(403, assertThrows(TestSocket.Rejected.class,
                () -> fromAnywhere.withHeader("Cookie", "session=1").socket("/echo")).status());
        }
    }

    @Test
    void aTicketSignsInABrowserOnceAndOnlyOnce() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            assertEquals(401, app.client().post("/_marlin/socket-ticket", null).status());
            TestResponse issued = app.client().as(ADA).post("/_marlin/socket-ticket", null);
            assertEquals(200, issued.status());
            assertEquals("no-store", issued.header("Cache-Control").orElse(null));
            String ticket = (String) ((Map<?, ?>) issued.json()).get("ticket");
            try (TestSocket ada = app.client().socket("/chat?room=lobby&ticket=" + ticket)) {
                assertEquals("ada", ((Map<?, ?>) ada.next("welcome").data()).get("user"));
            }
            assertEquals(401, assertThrows(TestSocket.Rejected.class,
                () -> app.client().socket("/chat?room=lobby&ticket=" + ticket)).status());
        }
    }

    @Test
    void rawTextAndBinaryGoToOnTextAndOnBinary() {
        try (TestApp app = TestApp.start(AppModule.class);
             TestSocket anyone = app.client().socket("/echo");
             TestSocket ada = app.client().as(ADA).socket("/echo")) {
            anyone.sendText("hello");
            assertEquals("hello", anyone.next().text());
            ada.sendText("hello");
            assertEquals("ada: hello", ada.next().text(), "a public socket still knows who signed in");
            anyone.sendBinary(new byte[] {1, 2, 3});
            assertArrayEquals(new byte[] {1, 2, 3}, anyone.nextBinary());
        }
    }

    @Test
    void aSocketThatTakesNoBinaryClosesWith1003() {
        try (TestApp app = TestApp.start(AppModule.class);
             TestSocket ada = app.client().as(ADA).socket("/chat?room=lobby")) {
            ada.next("welcome");
            ada.sendBinary(new byte[] {1});
            assertEquals(new TestSocket.Closed(1003, "This socket takes text messages"), ada.closed());
            assertEquals(1003, waitForClose(app.get(ChatSocket.class).closed).code(), "@OnClose ran with the reason");
        }
    }

    @Test
    void aMessageOverTheLimitClosesWith1009AndTooManyWith1008() {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.sockets.max-message-size", "1KB")
                 .property("marlin.sockets.max-messages-per-second", "5").start()) {
            try (TestSocket ada = app.client().as(ADA).socket("/chat?room=lobby")) {
                ada.next("welcome");
                ada.send("say", Map.of("text", "x".repeat(2000)));
                assertEquals(CloseReason.TOO_LARGE, ada.closed().code());
            }
            try (TestSocket ada = app.client().as(ADA).socket("/chat?room=lobby")) {
                ada.next("welcome");
                // The sixth message is one over the limit; nothing is sent after it, since the server
                // closes at once and a later send would fail on the closed socket.
                for (int i = 0; i < 6; i++) {
                    ada.send("say", Map.of("text", "hi"));
                }
                assertEquals(new TestSocket.Closed(1008, "Over 5 messages a second"), ada.closed());
            }
        }
    }

    @Test
    void aConnectionClosesWith4401WhenTheCallersTokenExpires() {
        try (TestApp app = TestApp.start(AppModule.class);
             TestSocket ada = app.client().as(ADA.claim("exp", Instant.now().plusSeconds(2).getEpochSecond()))
                 .socket("/chat?room=lobby")) {
            ada.next("welcome");
            assertEquals(new TestSocket.Closed(CloseReason.TOKEN_EXPIRED, "Token expired"), ada.closed());
        }
    }

    @Test
    void shuttingDownClosesConnectionsWith1001() {
        TestApp app = TestApp.start(AppModule.class);
        try (TestSocket ada = app.client().as(ADA).socket("/chat?room=lobby")) {
            ada.next("welcome");
            app.close();
            assertEquals(new TestSocket.Closed(1001, "Server shutting down"), ada.closed());
        }
    }

    @Test
    void aClientThatDoesNotReadIsClosedWith1013() throws Exception {
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.sockets.send-queue", "16").start()) {
            URI uri = URI.create(app.url());
            try (Socket raw = new Socket(uri.getHost(), uri.getPort())) {
                raw.setReceiveBufferSize(4096);
                String answer = handshake(raw, "/flood", "");
                assertTrue(answer.startsWith("HTTP/1.1 101"), answer);
                // Never read: the server's writer blocks, its queue fills, and it gives up on us.
                CloseReason reason = waitForClose(app.get(FloodSocket.class).closed);
                assertEquals(CloseReason.TOO_SLOW, reason.code());
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static CloseReason waitForClose(List<CloseReason> closed) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (closed.isEmpty() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(!closed.isEmpty(), "@OnClose didn't run within 10s");
        return closed.getFirst();
    }

    /** A handshake over a plain socket, returning the answer's head and as much body as came. */
    private static String handshake(String baseUrl, String path, String extraHeaders, boolean keep) throws Exception {
        URI uri = URI.create(baseUrl);
        try (Socket raw = new Socket(uri.getHost(), uri.getPort())) {
            raw.setSoTimeout(5_000);
            String head = handshake(raw, path, extraHeaders);
            byte[] rest = raw.getInputStream().readNBytes(Math.max(0, raw.getInputStream().available()));
            return head + new String(rest, StandardCharsets.UTF_8);
        }
    }

    private static String handshake(Socket raw, String path, String extraHeaders) throws Exception {
        String key = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        OutputStream out = raw.getOutputStream();
        out.write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n" + extraHeaders + "\r\n")
            .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = raw.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            head.append((char) b);
        }
        return head.toString();
    }
}
