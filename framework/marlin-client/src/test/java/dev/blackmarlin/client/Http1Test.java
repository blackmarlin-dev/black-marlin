package dev.blackmarlin.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The HTTP/1.1 client under Http and marlin-gateway, against an upstream that answers with exact bytes. */
class Http1Test {

    /**
     * An upstream on a raw socket: for each request on each connection, the script gets the
     * connection's number and the request's head, and returns the bytes to answer with, or null to
     * close the connection without answering.
     */
    static final class Upstream implements AutoCloseable {
        /** Ends an answer after which the connection closes without saying so, as an idle timeout does. */
        static final String CLOSE_AFTER = "\u0000close-after";

        final ServerSocket server;
        final List<String> heads = new CopyOnWriteArrayList<>();
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final AtomicInteger connections = new AtomicInteger();

        Upstream(BiFunction<Integer, String, String> script) throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        int number = connections.incrementAndGet();
                        Thread.ofVirtual().start(() -> serve(socket, number, script));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        private void serve(Socket socket, int number, BiFunction<Integer, String, String> script) {
            try (socket) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                while (true) {
                    String head = readHead(in);
                    if (head == null) {
                        return;
                    }
                    heads.add(head);
                    bodies.add(readBody(in, head));
                    String answer = script.apply(number, head);
                    if (answer == null) {
                        return;
                    }
                    boolean closeAfter = answer.endsWith(CLOSE_AFTER);
                    if (closeAfter) {
                        answer = answer.substring(0, answer.length() - CLOSE_AFTER.length());
                    }
                    out.write(answer.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    if (closeAfter || answer.contains("Connection: close") || answer.startsWith("HTTP/1.0")) {
                        return;
                    }
                }
            } catch (IOException ignored) {
                // the client went away
            }
        }

        private static String readHead(InputStream in) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            int b;
            while ((b = in.read()) >= 0) {
                head.write(b);
                matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
                if (matched == 4) {
                    return head.toString(StandardCharsets.ISO_8859_1);
                }
            }
            return null;
        }

        private static String readBody(InputStream in, String head) throws IOException {
            String lower = head.toLowerCase();
            int at = lower.indexOf("content-length: ");
            if (at >= 0) {
                int length = Integer.parseInt(lower.substring(at + 16, lower.indexOf("\r\n", at)).strip());
                return new String(in.readNBytes(length), StandardCharsets.ISO_8859_1);
            }
            if (lower.contains("transfer-encoding: chunked")) {
                StringBuilder body = new StringBuilder();
                while (true) {
                    String size = readLine(in);
                    int n = Integer.parseInt(size, 16);
                    if (n == 0) {
                        readLine(in);
                        return body.toString();
                    }
                    body.append(new String(in.readNBytes(n), StandardCharsets.ISO_8859_1));
                    readLine(in);
                }
            }
            return "";
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = in.read()) != '\n') {
                if (b != '\r') {
                    line.append((char) b);
                }
            }
            return line.toString();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getLocalPort());
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    private Upstream upstream;
    private final Http1 client = new Http1(Duration.ofSeconds(2), Duration.ofSeconds(30), 8);

    @AfterEach
    void stop() throws IOException {
        if (upstream != null) {
            upstream.close();
        }
    }

    private Http1.Response get(String target) throws IOException {
        return send("GET", target, Map.of(), null, -1);
    }

    private Http1.Response send(String method, String target, Map<String, List<String>> headers, String body,
                                         long length) throws IOException {
        InputStream in = body == null ? null : new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        return client.send(new Http1.Request(method, upstream.uri(), target, headers, in, length,
            Duration.ofSeconds(2)));
    }

    private static String text(Http1.Response response) throws IOException {
        try (response) {
            return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String ok(String body) {
        return "HTTP/1.1 200 OK\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
    }

    @Test
    void theRequestLineCarriesThePathAndQueryExactlyAsGiven() throws Exception {
        upstream = new Upstream((c, head) -> ok("hi"));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("x-tag", List.of("a", "b"));
        assertEquals("hi", text(get("/a%2Fb/c?size=2&q=a%20b&size=1&flag")));
        String head = upstream.heads.getFirst();
        assertTrue(head.startsWith("GET /a%2Fb/c?size=2&q=a%20b&size=1&flag HTTP/1.1\r\n"), head);
        assertTrue(head.contains("\r\nHost: 127.0.0.1:" + upstream.server.getLocalPort() + "\r\n"), head);

        text(send("GET", "/", headers, null, -1));
        assertTrue(upstream.heads.get(1).contains("x-tag: a\r\nx-tag: b\r\n"), "each value on its own line");
    }

    @Test
    void aBodyGoesWithItsLengthOrChunkedWhenTheLengthIsntKnown() throws Exception {
        upstream = new Upstream((c, head) -> ok("ok"));
        text(send("POST", "/orders", Map.of(), "{\"a\":1}", 7));
        text(send("POST", "/orders", Map.of(), "streamed body", -1));
        assertTrue(upstream.heads.get(0).contains("Content-Length: 7\r\n"), upstream.heads.get(0));
        assertTrue(upstream.heads.get(1).contains("Transfer-Encoding: chunked\r\n"), upstream.heads.get(1));
        assertEquals(List.of("{\"a\":1}", "streamed body"), upstream.bodies);
    }

    @Test
    void connectionsAreReusedWhenTheBodyIsReadToItsEnd() throws Exception {
        upstream = new Upstream((c, head) -> head.startsWith("GET /chunked")
            ? "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;ext=1\r\nHello\r\n7\r\n, World\r\n0\r\nX-Trailer: t\r\n\r\n"
            : ok("plain"));
        assertEquals("Hello, World", text(get("/chunked")));
        assertEquals("plain", text(get("/plain")));
        assertEquals("Hello, World", text(get("/chunked")));
        assertEquals(1, upstream.connections.get(), "one connection for all three");
    }

    @Test
    void aBodyClosedBeforeItsEndClosesTheConnection() throws Exception {
        upstream = new Upstream((c, head) -> ok("a longer body than is read"));
        Http1.Response response = get("/");
        assertEquals('a', response.body().read());
        response.close();
        assertEquals("a longer body than is read", text(get("/")));
        assertEquals(2, upstream.connections.get(), "the half-read connection isn't reused");
    }

    @Test
    void connectionCloseAndHttp10AnswersArentReused() throws Exception {
        upstream = new Upstream((c, head) -> head.startsWith("GET /old")
            ? "HTTP/1.0 200 OK\r\n\r\nto the end"
            : "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok");
        assertEquals("ok", text(get("/close")));
        assertEquals("to the end", text(get("/old")));
        assertEquals("ok", text(get("/close")));
        assertEquals(3, upstream.connections.get());
    }

    @Test
    void anIdleConnectionTheUpstreamClosedIsRetriedOnceOnANewOne() throws Exception {
        // The first connection answers once, then closes without saying so, as a server's idle timeout does.
        upstream = new Upstream((c, head) -> c == 1 && upstream.heads.size() > 1 ? null : ok("fine"));
        assertEquals("fine", text(get("/one")));
        assertEquals("fine", text(get("/two")));
        assertEquals(2, upstream.connections.get());
    }

    @Test
    void aRequestThatMayHaveReachedTheServiceIsntSentTwice() throws Exception {
        upstream = new Upstream((c, head) -> c == 1 && upstream.heads.size() > 1 ? null : ok("fine"));
        assertEquals("fine", text(get("/one")));
        assertThrows(java.io.EOFException.class, () -> send("DELETE", "/orders/7", Map.of(), null, -1));
        assertEquals(2, upstream.heads.size(), "sent once");

        // With an Idempotency-Key, the service can tell a repeat, so it's sent again.
        upstream.close();
        upstream = new Upstream((c, head) -> c == 1 && upstream.heads.size() > 1 ? null : ok("fine"));
        assertEquals("fine", text(get("/one")));
        assertEquals("fine", text(send("DELETE", "/orders/7", Map.of("idempotency-key", List.of("k-1")), null, -1)));
    }

    @Test
    void aConnectionWithBytesBeyondTheAnswerIsntReused() throws Exception {
        upstream = new Upstream((c, head) -> ok("ok") + "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nforged");
        assertEquals("ok", text(get("/")));
        assertEquals("ok", text(get("/")));
        assertEquals(2, upstream.connections.get(), "the extra bytes aren't read as the next answer");
    }

    @Test
    void interimAnswersAreSkipped() throws Exception {
        upstream = new Upstream((c, head) -> "HTTP/1.1 103 Early Hints\r\nLink: </a.css>\r\n\r\n" + ok("final"));
        Http1.Response response = get("/");
        assertEquals(200, response.status());
        assertEquals("final", text(response));
    }

    @Test
    void headersComeBackInOrderWithTheirNamesAsSent() throws Exception {
        upstream = new Upstream((c, head) -> "HTTP/1.1 201 Created\r\nSet-Cookie: a=1\r\nX-Thing:  spaced  \r\n"
            + "set-cookie: b=2\r\nContent-Length: 0\r\n\r\n");
        Http1.Response response = get("/");
        assertEquals(201, response.status());
        assertEquals(0, response.length());
        assertEquals(List.of(new Http1.Header("Set-Cookie", "a=1"), new Http1.Header("X-Thing", "spaced"),
            new Http1.Header("set-cookie", "b=2"), new Http1.Header("Content-Length", "0")),
            response.headers());
        assertEquals("", text(response));
    }

    @Test
    void answersWhoseFramingIsAmbiguousOrMalformedAreRefused() throws Exception {
        List<String[]> cases = new ArrayList<>();
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n",
            "both Content-Length and Transfer-Encoding"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\nok", "two different Content-Length"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nTransfer-Encoding: ,\r\n\r\nok", "names no coding"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nTransfer-Encoding:\r\n\r\nok", "names no coding"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nContent-Length: +2\r\n\r\nok", "isn't a number"});
        cases.add(new String[] {"HTTP/1.1 200 OK\nContent-Length: 2\n\nok", "bare line feed"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nX-A: 1\r\n folded\r\nContent-Length: 0\r\n\r\n", "folds a header"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nBad Name: 1\r\n\r\n", "isn't \"name: value\""});
        cases.add(new String[] {"HTTP/2 200\r\n\r\n", "isn't HTTP/1.x"});
        cases.add(new String[] {"HTTP/1.1 2x0 OK\r\n\r\n", "isn't three digits"});
        cases.add(new String[] {"HTTP/1.1 101 Switching Protocols\r\n\r\n", "switched protocols"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nX-A: a\u0001b\r\n\r\n", "control character"});
        cases.add(new String[] {"HTTP/1.1 200 OK\r\nX-Big: " + "x".repeat(Http1.MAX_LINE) + "\r\n\r\n", "longer than"});
        for (String[] c : cases) {
            if (upstream != null) {
                upstream.close();
            }
            upstream = new Upstream((n, head) -> c[0]);
            Http1.InvalidResponse e = assertThrows(Http1.InvalidResponse.class, () -> text(get("/")), c[1]);
            assertTrue(e.getMessage().contains(c[1]), e.getMessage());
        }
    }

    @Test
    void aBodyCutShortIsAnErrorNotATruncatedAnswer() throws Exception {
        upstream = new Upstream((c, head) -> "HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nshort");
        Http1.Response response = get("/");
        assertThrows(java.io.EOFException.class, () -> response.body().readAllBytes());
    }

    @Test
    void nothingAFilterSetsCanSplitTheRequest() {
        upstream = null;
        URI uri = URI.create("http://127.0.0.1:1");
        assertThrows(IllegalArgumentException.class, () -> Http1.head(new Http1.Request("GET", uri,
            "/a b", Map.of(), null, -1, Duration.ofSeconds(1))));
        assertThrows(IllegalArgumentException.class, () -> Http1.head(new Http1.Request("GET", uri,
            "/", Map.of("x-a", List.of("1\r\nX-Injected: 2")), null, -1, Duration.ofSeconds(1))));
        assertThrows(IllegalArgumentException.class, () -> Http1.head(new Http1.Request("GET", uri,
            "/", Map.of("x a", List.of("1")), null, -1, Duration.ofSeconds(1))));
    }

    @Test
    void anUpstreamThatDoesntAnswerInTimeIsATimeoutAndNothingListeningIsAConnectFailure() throws Exception {
        upstream = new Upstream((c, head) -> {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ok("late");
        });
        assertThrows(SocketTimeoutException.class, () -> client.send(new Http1.Request("GET", upstream.uri(), "/",
            Map.of(), null, -1, Duration.ofMillis(300))));

        int port;
        try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        Http1.ConnectFailed e = assertThrows(Http1.ConnectFailed.class, () -> client.send(
            new Http1.Request("GET", URI.create("http://127.0.0.1:" + port), "/", Map.of(), null, -1,
                Duration.ofSeconds(1))));
        assertTrue(e.getMessage().contains("nothing accepted the connection"), e.getMessage());
    }
}
