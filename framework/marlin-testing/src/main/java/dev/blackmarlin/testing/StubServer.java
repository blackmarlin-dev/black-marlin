package dev.blackmarlin.testing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * A stand-in for another service, for testing code that calls it. Say what it answers, point the
 * client at {@link #url()}, then check what it was sent.
 *
 * <pre>{@code
 * try (StubServer github = StubServer.start();
 *      TestApp app = TestApp.builder(AppModule.class).property("marlin.clients.github.url", github.url()).start()) {
 *     github.on("GET", "/repos/{owner}/{repo}").reply(200, Map.of("name", "hello-world", "stars", 42));
 *
 *     app.client().get("/projects/octocat/hello-world").assertStatus(200);
 *
 *     assertEquals("/repos/octocat/hello-world", github.lastRequest().path());
 * }
 * }</pre>
 *
 * A path's {@code {placeholders}} match one segment each. A stub answers with its replies in
 * order, repeating the last; requests no stub matches get 404 saying which stub to add.
 */
public final class StubServer implements AutoCloseable {

    private final HttpServer server;
    private final List<Stub> stubs = new CopyOnWriteArrayList<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    private StubServer(HttpServer server) {
        this.server = server;
    }

    /** Starts a stub server on a free port of 127.0.0.1. */
    public static StubServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            StubServer stub = new StubServer(server);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", stub::handle);
            server.start();
            return stub;
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't start a stub server on 127.0.0.1: " + e.getMessage(), e);
        }
    }

    /** Where it listens, such as {@code http://127.0.0.1:53124}, with no trailing slash. */
    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Answers {@code method} requests to {@code path}. The newest matching stub wins. */
    public Stub on(String method, String path) {
        Stub stub = new Stub(method.toUpperCase(java.util.Locale.ROOT), path);
        stubs.addFirst(stub);
        return stub;
    }

    /** Every request received, oldest first. */
    public List<Request> requests() {
        return List.copyOf(requests);
    }

    /** The newest request. Fails when none came. */
    public Request lastRequest() {
        if (requests.isEmpty()) {
            throw new AssertionError("The stub server at " + url() + " got no requests. Check that the client's URL points at it.");
        }
        return requests.getLast();
    }

    /** Forgets the stubs and the requests. */
    public void reset() {
        stubs.clear();
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k, List.copyOf(v)));
            Request request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(), Collections.unmodifiableMap(headers), exchange.getRequestBody().readAllBytes());
            requests.add(request);
            Reply reply = null;
            for (Stub stub : stubs) {
                if (stub.matches(request)) {
                    reply = stub.next();
                    break;
                }
            }
            if (reply == null) {
                reply = new Reply(404, Map.of("Content-Type", "application/problem+json"), Json.writeBytes(Map.of("status", 404,
                    "detail", "No stub for " + request.method() + " " + request.path() + ". Add stub.on(\"" + request.method()
                        + "\", \"" + request.path() + "\").reply(...).")), Duration.ZERO);
            }
            if (!reply.delay().isZero()) {
                try {
                    Thread.sleep(reply.delay());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            reply.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            boolean empty = reply.body().length == 0 || reply.status() == 204 || "HEAD".equals(request.method());
            exchange.sendResponseHeaders(reply.status(), empty ? -1 : reply.body().length);
            if (!empty) {
                exchange.getResponseBody().write(reply.body());
            }
        } catch (IOException e) {
            // The client went away, as in a timeout test.
        }
    }

    /** One stubbed route: its replies, in order. */
    public static final class Stub {

        private final String method;
        private final String path;
        private final Pattern pattern;
        private final List<Reply> replies = new ArrayList<>();
        private int next;

        private Stub(String method, String path) {
            this.method = method;
            this.path = path;
            StringBuilder regex = new StringBuilder();
            for (String part : path.split("((?=\\{[^/}]+})|(?<=}))")) {
                regex.append(part.startsWith("{") && part.endsWith("}") ? "[^/]+" : Pattern.quote(part));
            }
            this.pattern = Pattern.compile(regex.toString());
        }

        /** Answers with a status and no body. */
        public Stub reply(int status) {
            return add(new Reply(status, Map.of(), new byte[0], Duration.ZERO));
        }

        /** Answers with a status and {@code body} as JSON. */
        public Stub reply(int status, Object body) {
            return add(new Reply(status, Map.of("Content-Type", "application/json"), Json.writeBytes(body), Duration.ZERO));
        }

        /** Answers with a status, text and a content type. */
        public Stub replyText(int status, String text, String contentType) {
            return add(new Reply(status, Map.of("Content-Type", contentType), text.getBytes(StandardCharsets.UTF_8), Duration.ZERO));
        }

        /**
         * Answers with a status, bytes as they are and a content type, such as a gzipped body with
         * {@code .header("Content-Encoding", "gzip")}.
         */
        public Stub replyBytes(int status, byte[] body, String contentType) {
            return add(new Reply(status, Map.of("Content-Type", contentType), body.clone(), Duration.ZERO));
        }

        /** Adds a header to the last reply, such as {@code Retry-After}. */
        public Stub header(String name, String value) {
            Reply last = last("header");
            Map<String, String> headers = new LinkedHashMap<>(last.headers());
            headers.put(name, value);
            replies.set(replies.size() - 1, new Reply(last.status(), headers, last.body(), last.delay()));
            return this;
        }

        /** Waits before sending the last reply, to test timeouts. */
        public Stub delay(Duration delay) {
            Reply last = last("delay");
            replies.set(replies.size() - 1, new Reply(last.status(), last.headers(), last.body(), delay));
            return this;
        }

        private Reply last(String what) {
            if (replies.isEmpty()) {
                throw new IllegalStateException("Call reply(...) before " + what + "(...): it changes the last reply.");
            }
            return replies.getLast();
        }

        private Stub add(Reply reply) {
            synchronized (this) {
                replies.add(reply);
            }
            return this;
        }

        private boolean matches(Request request) {
            return (method.equals("*") || method.equals(request.method())) && pattern.matcher(request.path()).matches();
        }

        private synchronized Reply next() {
            if (replies.isEmpty()) {
                throw new IllegalStateException("The stub for " + method + " " + path + " has no reply. Add .reply(status).");
            }
            Reply reply = replies.get(Math.min(next, replies.size() - 1));
            next++;
            return reply;
        }
    }

    private record Reply(int status, Map<String, String> headers, byte[] body, Duration delay) {
    }

    /**
     * A request the stub server received.
     *
     * @param path  the path as sent, still percent-encoded
     * @param query the raw query string, or null
     */
    public record Request(String method, String path, String query, Map<String, List<String>> headers, byte[] body) {

        /** The first value of a header. */
        public Optional<String> header(String name) {
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
        }

        /** Every value of a query parameter, decoded. */
        public List<String> queryValues(String name) {
            List<String> out = new ArrayList<>();
            if (query != null) {
                for (String pair : query.split("&")) {
                    int eq = pair.indexOf('=');
                    String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                    if (key.equals(name)) {
                        out.add(eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                    }
                }
            }
            return out;
        }

        /** The first value of a query parameter, decoded. */
        public Optional<String> queryParam(String name) {
            List<String> values = queryValues(name);
            return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
        }

        /** The body as UTF-8 text. */
        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /** The body decoded from JSON. */
        public <T> T json(Class<T> type) {
            return Json.read(body, type);
        }
    }
}
