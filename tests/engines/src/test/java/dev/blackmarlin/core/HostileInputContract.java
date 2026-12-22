package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpMethod;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Hostile input every engine must survive (ADR 0044): requests sent over raw sockets that are
 * malformed, try to smuggle a second request, go over the limits, use paths that pass for others,
 * or arrive too slowly. Each must end with a refusal (4xx, 501 or 505) or a closed connection,
 * never a 200 or a 500, and the server must answer a normal request afterwards.
 *
 * <p>Run with short limits so the slow-client cases take seconds. The JDK server reads its limits
 * once per JVM, so this class runs in a JVM of its own (see build.gradle.kts).
 */
abstract class HostileInputContract {

    abstract String engine();

    static final class Jdk extends HostileInputContract {
        @Override
        String engine() {
            return "jdk";
        }
    }

    static final class Helidon extends HostileInputContract {
        @Override
        String engine() {
            return "helidon";
        }
    }

    /** No status: the server closed the connection without answering. */
    static final int CLOSED = -1;
    /** No status: the server neither answered nor closed within the wait. */
    static final int SILENT = -2;

    record Outcome(int status, long millis, String head, String body) {
        @Override
        public String toString() {
            return (status == CLOSED ? "closed" : status == SILENT ? "no answer" : head) + " after " + millis + "ms"
                + (body.isBlank() ? "" : ": " + body.substring(0, Math.min(160, body.length())));
        }
    }

    private RunningApp app;
    private final List<String> handled = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() {
        Config config = Config.load(Path.of("."), new String[] {
            "--marlin.server.port=0", "--marlin.server.host=127.0.0.1", "--marlin.server.engine=" + engine(),
            "--marlin.server.max-request-line=2KB", "--marlin.server.max-header-size=4KB",
            "--marlin.server.header-timeout=1s", "--marlin.server.read-timeout=1s", "--marlin.server.idle-timeout=2s",
            "--marlin.server.max-connections=40", "--marlin.server.max-body-size=1KB"},
            Map.of(), HostileInputContract.class.getClassLoader());
        MarlinApp marlin = new MarlinApp(config);
        marlin.route(HttpMethod.GET, "/hello", List.of(), ctx -> {
            handled.add("hello");
            ctx.text("hi");
        }, "hostile#hello");
        marlin.route(HttpMethod.GET, "/smuggled", List.of(), ctx -> {
            handled.add("smuggled");
            ctx.text("smuggled");
        }, "hostile#smuggled");
        marlin.route(HttpMethod.POST, "/echo", List.of(), ctx -> ctx.text("len=" + ctx.bodyBytes().length), "hostile#echo");
        marlin.route(HttpMethod.GET, "/header", List.of(), ctx -> ctx.text(ctx.header("X-A").orElse("-")), "hostile#header");
        marlin.route(HttpMethod.GET, "/files/{name}", List.of(), ctx -> ctx.text("name=" + ctx.pathParam("name")), "hostile#files");
        app = marlin.listen();
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    // ------------------------------------------------------------------ malformed requests

    @Test
    void malformedRequestsAreRefused() throws Exception {
        Map<String, String> requests = new LinkedHashMap<>();
        requests.put("garbage request line", "GARBAGE\r\n\r\n");
        requests.put("request line without a version", "GET /hello\r\n\r\n");
        requests.put("unknown HTTP version", "GET /hello HTTP/9.9\r\nHost: x\r\n\r\n");
        requests.put("unknown method", "BREW /hello HTTP/1.1\r\nHost: x\r\n\r\n");
        requests.put("space in a header name", "GET /hello HTTP/1.1\r\nHost: x\r\nBad Name: v\r\n\r\n");
        requests.put("space before the colon", "GET /hello HTTP/1.1\r\nHost: x\r\nX-A : v\r\n\r\n");
        requests.put("separator in a header name", "GET /hello HTTP/1.1\r\nHost: x\r\nBa(d: v\r\n\r\n");
        requests.put("NUL in a header value", "GET /hello HTTP/1.1\r\nHost: x\r\nX-A: a\0b\r\n\r\n");
        requests.put("bare LF in a header value", "GET /hello HTTP/1.1\r\nHost: x\r\nX-A: a\nb\r\n\r\n");
        requests.put("no Host", "GET /hello HTTP/1.1\r\n\r\n");
        requests.put("two Hosts", "GET /hello HTTP/1.1\r\nHost: x\r\nHost: y\r\n\r\n");
        requests.put("unsupported transfer coding", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n");
        requests.put("unknown transfer coding", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: xchunked\r\nContent-Length: 0\r\n\r\n");
        requests.put("negative Content-Length", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: -1\r\n\r\n");
        requests.put("signed Content-Length", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: +3\r\n\r\nabc");
        requests.put("Content-Length list", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 3, 5\r\n\r\nabcde");
        requests.put("enormous Content-Length", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 99999999999999999999\r\n\r\n");
        List<String> failures = new ArrayList<>();
        for (var request : requests.entrySet()) {
            Outcome outcome = send(request.getValue());
            if (!refused(outcome)) {
                failures.add(request.getKey() + " -> " + outcome);
            }
        }
        assertTrue(failures.isEmpty(), engine() + " accepted or failed on:\n" + String.join("\n", failures));
        assertFalse(handled.contains("hello"), "no malformed request reached a handler");
        assertServesANormalRequest();
    }

    @Test
    void obsoleteLineFoldingIsRefusedOrJoinedIntoOneValue() throws Exception {
        Outcome outcome = send("GET /header HTTP/1.1\r\nHost: x\r\nX-A: a\r\n b\r\nConnection: close\r\n\r\n");
        if (outcome.status() == 200) {
            assertFalse(outcome.body().contains("\r") || outcome.body().contains("\n"), "folded value kept a line break: " + outcome);
        } else {
            assertTrue(refused(outcome), outcome.toString());
        }
    }

    // ------------------------------------------------------------------ smuggling

    @Test
    void requestSmugglingIsRefused() throws Exception {
        String smuggled = "GET /smuggled HTTP/1.1\r\nHost: x\r\n\r\n";
        Map<String, String> requests = new LinkedHashMap<>();
        requests.put("Content-Length and chunked", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\n"
            + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n" + smuggled);
        requests.put("chunked and Content-Length", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n"
            + "Content-Length: 40\r\n\r\n0\r\n\r\n" + smuggled);
        requests.put("two different Content-Lengths", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n"
            + "Content-Length: 40\r\n\r\nabc" + smuggled);
        for (var request : requests.entrySet()) {
            Outcome outcome = send(request.getValue());
            assertTrue(outcome.status() == 400 || outcome.status() == CLOSED, request.getKey() + " -> " + outcome);
        }
        assertFalse(handled.contains("smuggled"), "a smuggled request reached its handler");
        assertServesANormalRequest();
    }

    @Test
    void malformedChunksAreTheClientsError() throws Exception {
        Map<String, String> requests = new LinkedHashMap<>();
        requests.put("chunk size that isn't hex", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\nab\r\n0\r\n\r\n");
        requests.put("enormous chunk size", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\nFFFFFFFFFFFFFFFFFFFF\r\nab\r\n0\r\n\r\n");
        for (var request : requests.entrySet()) {
            Outcome outcome = send(request.getValue());
            assertTrue(Set.of(400, 413, CLOSED).contains(outcome.status()), request.getKey() + " -> " + outcome);
        }
        assertServesANormalRequest();
    }

    // ------------------------------------------------------------------ limits

    @Test
    void requestLinesAndHeadersOverTheLimitsAre414And431() throws Exception {
        String under = "a".repeat(1500);
        assertEquals(200, send("GET /hello?q=" + under + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").status(),
            "a request line under max-request-line is served");
        assertEquals(200, send("GET /hello HTTP/1.1\r\nHost: x\r\nX-Big: " + "a".repeat(3000) + "\r\nConnection: close\r\n\r\n").status(),
            "headers under max-header-size are served");

        Outcome longLine = send("GET /hello?q=" + "a".repeat(3000) + " HTTP/1.1\r\nHost: x\r\n\r\n");
        assertTrue(longLine.status() == 414 || longLine.status() == CLOSED, longLine.toString());
        Outcome bigHeaders = send("GET /hello HTTP/1.1\r\nHost: x\r\nX-Big: " + "a".repeat(5000) + "\r\n\r\n");
        assertTrue(bigHeaders.status() == 431 || bigHeaders.status() == CLOSED, bigHeaders.toString());
        StringBuilder many = new StringBuilder("GET /hello HTTP/1.1\r\nHost: x\r\n");
        for (int i = 0; i < 600; i++) {
            many.append("X-").append(i).append(": v\r\n");
        }
        Outcome manyHeaders = send(many + "\r\n");
        assertTrue(Set.of(400, 431, CLOSED).contains(manyHeaders.status()), "600 small headers, over 4KB together: " + manyHeaders);
        assertServesANormalRequest();
    }

    // ------------------------------------------------------------------ paths

    @Test
    void pathsThatPassForOthersAre400() throws Exception {
        Map<String, String> paths = new LinkedHashMap<>();
        paths.put("raw byte 0xFF", "/files/\u00ff");
        paths.put("escapes that aren't UTF-8", "/files/caf%C3%28");
        paths.put("malformed escape", "/files/a%zz");
        paths.put("encoded NUL", "/files/a%00b");
        paths.put("encoded slash", "/files/..%2F..%2Fetc%2Fpasswd");
        paths.put("encoded backslash", "/files/..%5C..%5Cwindows");
        paths.put("encoded dot segment", "/files/%2e%2e");
        paths.put("dot segment", "/files/../hello");
        List<String> failures = new ArrayList<>();
        for (var path : paths.entrySet()) {
            Outcome outcome = send("GET " + path.getValue() + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
            if (outcome.status() != 400 && outcome.status() != CLOSED) {
                failures.add(path.getKey() + " (" + path.getValue() + ") -> " + outcome);
            }
        }
        assertTrue(failures.isEmpty(), engine() + " let through:\n" + String.join("\n", failures));

        assertEquals("name=%2F", send("GET /files/%252F HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").body(),
            "a path is decoded once: %252F is the text %2F");
        assertEquals("name=100%", send("GET /files/100%25 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").body());
        assertEquals("name=café", new String(send("GET /files/caf%C3%A9 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            .body().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
        assertServesANormalRequest();
    }

    // ------------------------------------------------------------------ slow clients

    @Test
    void headersSentAByteAtATimeAreCutOff() throws Exception {
        Outcome outcome = trickle("GET /hello HTTP/1.1\r\nHost: x\r\nX-Slow: " + "a".repeat(60) + "\r\n\r\n", 100, 8000);
        assertTrue(outcome.status() == 408 || outcome.status() == CLOSED, outcome.toString());
        assertTrue(outcome.millis() < 5000, "cut off near header-timeout (1s): " + outcome);
        assertServesANormalRequest();
    }

    @Test
    void headersThatNeverEndAreCutOff() throws Exception {
        Outcome outcome = send("GET /hello HTTP/1.1\r\nHost: x\r\nX-A: b\r\n", 8000);
        assertTrue(outcome.status() == 408 || outcome.status() == CLOSED, outcome.toString());
        assertTrue(outcome.millis() < 5000, "cut off near header-timeout (1s): " + outcome);
    }

    @Test
    void aBodyThatStopsArrivingIsCutOff() throws Exception {
        Outcome outcome = send("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 10\r\n\r\nabc", 8000);
        assertTrue(outcome.status() == 408 || outcome.status() == CLOSED, outcome.toString());
        assertTrue(outcome.millis() < 5000, "cut off near read-timeout (1s): " + outcome);
        assertServesANormalRequest();
    }

    @Test
    void idleConnectionsAreClosed() throws Exception {
        Outcome silent = send("", 10_000);
        assertEquals(CLOSED, silent.status(), "a connection that sends nothing: " + silent);
        assertTrue(silent.millis() < 6000, "closed near idle-timeout (2s): " + silent);

        try (Socket socket = new Socket("127.0.0.1", app.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(bytes("GET /hello HTTP/1.1\r\nHost: x\r\n\r\n"));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[4096];
            assertTrue(in.read(buffer) > 0, "the first request is answered");
            long idleSince = System.nanoTime();
            int next;
            try {
                while ((next = in.read(buffer)) > 0) {
                    // The rest of the first response.
                }
            } catch (IOException reset) {
                next = -1;
            }
            long idle = (System.nanoTime() - idleSince) / 1_000_000;
            assertEquals(-1, next);
            assertTrue(idle < 6000, "a keep-alive connection is closed near idle-timeout (2s), took " + idle + "ms");
        }
    }

    @Test
    void connectionsPastTheLimitAreNotServedUntilOthersClose() throws Exception {
        List<Socket> idle = new ArrayList<>();
        try {
            for (int i = 0; i < 40; i++) {
                idle.add(new Socket("127.0.0.1", app.port()));
            }
            Thread.sleep(300);
            Outcome extra = send("GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n", 500);
            assertTrue(extra.status() == SILENT || extra.status() == CLOSED || extra.status() == 503,
                "the 41st connection isn't served while 40 are open: " + extra);
        } finally {
            for (Socket socket : idle) {
                socket.close();
            }
        }
        long deadline = System.nanoTime() + 5_000_000_000L;
        Outcome after;
        do {
            after = send("GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n", 2000);
        } while (after.status() != 200 && System.nanoTime() < deadline);
        assertEquals(200, after.status(), "served once the others closed: " + after);
    }

    // ------------------------------------------------------------------ helpers

    private void assertServesANormalRequest() {
        Outcome outcome = send("GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        assertEquals(200, outcome.status(), "a normal request afterwards: " + outcome);
        assertEquals("hi", outcome.body());
    }

    /** A 4xx other than 404, a 501 or 505, or a closed connection: never a 2xx, a 404 or a 500. */
    private static boolean refused(Outcome outcome) {
        int status = outcome.status();
        return status == CLOSED || (status >= 400 && status < 500 && status != 404) || status == 501 || status == 505;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private Outcome send(String request) {
        return send(request, 4000);
    }

    private Outcome send(String request, int waitMillis) {
        return exchange(bytes(request), 0, waitMillis);
    }

    private Outcome trickle(String request, int millisPerByte, int waitMillis) {
        return exchange(bytes(request), millisPerByte, waitMillis);
    }

    private Outcome exchange(byte[] request, int millisPerByte, int waitMillis) {
        long start = System.nanoTime();
        try (Socket socket = new Socket("127.0.0.1", app.port())) {
            socket.setSoTimeout(waitMillis);
            OutputStream out = socket.getOutputStream();
            try {
                if (millisPerByte > 0) {
                    for (byte b : request) {
                        out.write(b);
                        out.flush();
                        Thread.sleep(millisPerByte);
                    }
                } else if (request.length > 0) {
                    out.write(request);
                    out.flush();
                }
            } catch (IOException closedWhileSending) {
                // The server closed the connection: read whatever it answered first.
            }
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[8192];
            try {
                int n;
                while ((n = in.read(buffer)) > 0) {
                    received.write(buffer, 0, n);
                    if (complete(received)) {
                        break;
                    }
                }
            } catch (SocketTimeoutException timeout) {
                if (received.size() == 0) {
                    return new Outcome(SILENT, millis(start), "", "");
                }
            } catch (IOException reset) {
                // Answered and reset, or reset without an answer.
            }
            if (received.size() == 0) {
                return new Outcome(CLOSED, millis(start), "", "");
            }
            String text = received.toString(StandardCharsets.ISO_8859_1);
            int split = text.indexOf("\r\n\r\n");
            String head = split < 0 ? text : text.substring(0, split);
            String body = split < 0 ? "" : text.substring(split + 4);
            String statusLine = head.lines().findFirst().orElse("");
            String[] parts = statusLine.split(" ");
            int status = parts.length > 1 && parts[1].matches("\\d{3}") ? Integer.parseInt(parts[1]) : CLOSED;
            return new Outcome(status, millis(start), statusLine, body);
        } catch (IOException | InterruptedException e) {
            return new Outcome(CLOSED, millis(start), "", e.toString());
        }
    }

    /** Whether a whole response with a Content-Length has arrived. */
    private static boolean complete(ByteArrayOutputStream received) {
        String text = received.toString(StandardCharsets.ISO_8859_1);
        int split = text.indexOf("\r\n\r\n");
        if (split < 0) {
            return false;
        }
        for (String line : text.substring(0, split).split("\r\n")) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                return text.length() - split - 4 >= Integer.parseInt(line.substring(15).strip());
            }
        }
        return false;
    }

    private static long millis(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
