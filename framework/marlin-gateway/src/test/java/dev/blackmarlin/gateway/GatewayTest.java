package dev.blackmarlin.gateway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.gateway.app.GatewayAppModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Routes under marlin.gateway.routes, sent to the service behind them (ADR 0066, phase 1). */
class GatewayTest {

    /** 3 MB, more than one buffer anywhere on the way, so it has to stream. */
    private static final byte[] BIG = new byte[3 * 1024 * 1024];

    static {
        for (int i = 0; i < BIG.length; i++) {
            BIG[i] = (byte) (i * 31);
        }
    }

    private HttpServer upstream;
    private String upstreamUrl;
    private final AtomicInteger calls = new AtomicInteger();
    /** The last request the upstream got. */
    private volatile String method;
    private volatile String path;
    private volatile String query;
    private volatile Map<String, List<String>> headers;
    private volatile byte[] body;

    @BeforeEach
    void startUpstream() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", this::serve);
        upstream.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        upstream.start();
        upstreamUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    @AfterEach
    void stopUpstream() {
        upstream.stop(0);
    }

    private void serve(HttpExchange exchange) throws java.io.IOException {
        calls.incrementAndGet();
        method = exchange.getRequestMethod();
        path = exchange.getRequestURI().getRawPath();
        query = exchange.getRequestURI().getRawQuery();
        Map<String, List<String>> seen = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        seen.putAll(exchange.getRequestHeaders());
        headers = seen;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        String last = path.substring(path.lastIndexOf('/') + 1);
        switch (last) {
            case "slow" -> {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(200, -1);
            }
            case "big" -> {
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int at = 0; at < BIG.length; at += 64 * 1024) {
                        out.write(BIG, at, Math.min(64 * 1024, BIG.length - at));
                    }
                }
            }
            default -> {
                exchange.getResponseHeaders().add("Content-Type", "text/plain");
                exchange.getResponseHeaders().add("X-Upstream", "yes");
                exchange.getResponseHeaders().add("Vary", "Accept");
                exchange.getResponseHeaders().add("Vary", "Origin");
                exchange.getResponseHeaders().add("Set-Cookie", "a=1; Path=/; HttpOnly");
                exchange.getResponseHeaders().add("Set-Cookie", "b=2; Path=/; Expires=Wed, 01 Jan 2031 00:00:00 GMT");
                exchange.getResponseHeaders().add("Keep-Alive", "timeout=5");
                byte[] answer = ("got " + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(201, answer.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(answer);
                }
            }
        }
    }

    private TestApp gateway(String... settings) {
        TestApp.Builder builder = TestApp.builder(GatewayAppModule.class)
            .property("marlin.gateway.routes.orders.path", "/api/orders/**")
            .property("marlin.gateway.routes.orders.to", upstreamUrl)
            .property("marlin.gateway.routes.orders.strip-prefix", "1")
            .property("marlin.gateway.routes.orders.access", "public")
            .property("marlin.gateway.routes.admin.path", "/api/admin/**")
            .property("marlin.gateway.routes.admin.to", upstreamUrl + "/internal")
            .property("marlin.gateway.routes.admin.access.roles", "admin");
        for (int i = 0; i < settings.length; i += 2) {
            builder.property(settings[i], settings[i + 1]);
        }
        return builder.start();
    }

    @Test
    void aRequestGoesUpstreamWithItsMethodPathQueryHeadersAndBody() {
        try (TestApp app = gateway()) {
            TestResponse response = app.client().withHeader("X-Custom", "kept")
                .send("POST", "/api/orders/42/lines?size=2&q=a%20b", "{\"sku\":\"A-1\"}");
            assertEquals(201, response.status());
            assertEquals("got {\"sku\":\"A-1\"}", response.body());
            assertEquals("yes", response.header("X-Upstream").orElseThrow());
            assertEquals("POST", method);
            assertEquals("/orders/42/lines", path, "strip-prefix 1 drops /api");
            assertEquals("size=2&q=a%20b", query, "the query goes as the client sent it");
            assertEquals(List.of("kept"), headers.get("X-Custom"));
            assertEquals(List.of("application/json"), headers.get("Content-Type"));
            assertEquals(List.of("127.0.0.1"), headers.get("X-Forwarded-For"));
            assertEquals(List.of("http"), headers.get("X-Forwarded-Proto"));
            assertTrue(headers.get("X-Forwarded-Host").getFirst().startsWith("127.0.0.1:"));
            assertEquals(response.header("X-Request-Id").orElseThrow(), headers.get("X-Request-Id").getFirst(),
                "the upstream logs the same request id as the gateway");
            assertEquals(List.of("orders"), headers.get("X-Stamp"), "the filter ran");
        }
    }

    @Test
    void theGatewayIsAHopOfTheCallersTrace() {
        try (TestApp app = gateway()) {
            TestResponse response = app.client().withHeader("traceparent",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01").get("/api/orders/1");
            assertEquals(201, response.status());
            String sent = headers.get("traceparent").getFirst();
            assertTrue(sent.startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-") && sent.endsWith("-01"), sent);
            assertFalse(sent.contains("00f067aa0ba902b7"), "the service's parent is the gateway's span, not the caller's");
        }
    }

    @Test
    void theAppsOwnRoutesAndFrameworkPathsStayLocal() {
        try (TestApp app = gateway("marlin.gateway.routes.everything.path", "/**",
            "marlin.gateway.routes.everything.to", upstreamUrl, "marlin.gateway.routes.everything.access", "public",
            "marlin.gateway.routes.everything.methods", "POST")) {
            assertEquals("\"home\"", app.client().get("/home").body(), "GET isn't one of the catch-all route's methods");
            assertEquals(200, app.client().get("/health").status());
            assertEquals(0, calls.get());
            assertEquals(201, app.client().post("/home", "{}").status(), "POST /home goes upstream");
            assertEquals("/home", path);
        }
    }

    @Test
    void responsesKeepEveryCookieAndFoldRepeatedHeadersButNotHopByHopOnes() {
        try (TestApp app = gateway()) {
            TestResponse response = app.client().get("/api/orders/1");
            assertEquals(List.of("a=1; Path=/; HttpOnly", "b=2; Path=/; Expires=Wed, 01 Jan 2031 00:00:00 GMT"),
                response.headers().get("set-cookie"));
            assertEquals("Accept, Origin", response.header("Vary").orElseThrow());
            assertTrue(response.header("Keep-Alive").isEmpty());
        }
    }

    @Test
    void headersNamedInConnectionAndHopByHopOnesStayAtTheGateway() throws Exception {
        try (TestApp app = gateway()) {
            int port = port(app);
            try (Socket socket = new Socket("127.0.0.1", port)) {
                OutputStream out = socket.getOutputStream();
                out.write(("GET /api/orders/1 HTTP/1.1\r\nHost: shop.example\r\nConnection: close, X-Secret, close\r\n"
                    + "X-Secret: hop\r\nTE: trailers\r\nProxy-Authorization: Basic eDp5\r\nX-Forwarded-For: 6.6.6.6\r\n"
                    + "X-Kept: yes\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(answer.startsWith("HTTP/1.1 201"), answer);
            }
            assertEquals(List.of("yes"), headers.get("X-Kept"));
            assertNull(headers.get("X-Secret"));
            assertNull(headers.get("TE"));
            assertNull(headers.get("Proxy-Authorization"));
            assertEquals(List.of("127.0.0.1"), headers.get("X-Forwarded-For"),
                "a client's own X-Forwarded-For is dropped unless it came through a trusted proxy");
            assertEquals(List.of("shop.example"), headers.get("X-Forwarded-Host"));
        }
    }

    @Test
    void behindATrustedProxyItsForwardingHeadersAreKeptAndExtended() {
        try (TestApp app = gateway("marlin.server.trusted-proxies", "127.0.0.1")) {
            assertEquals(201, app.client().withHeader("X-Forwarded-For", "203.0.113.7")
                .withHeader("X-Forwarded-Proto", "https").get("/api/orders/1").status());
            assertEquals(List.of("203.0.113.7, 127.0.0.1"), headers.get("X-Forwarded-For"));
            assertEquals(List.of("https"), headers.get("X-Forwarded-Proto"));
            assertEquals(201, app.client().withHeader("X-Forwarded-Proto", "https").get("/api/orders/1").status());
            assertEquals(List.of("https"), headers.get("X-Forwarded-Proto"), "a trusted proxy that sends no X-Forwarded-For");
        }
    }

    @Test
    void routesCheckWhoIsCalling() {
        try (TestApp app = gateway()) {
            assertEquals(401, app.client().get("/api/admin/stats").status());
            assertEquals(403, app.client().as(TestUser.of("ann")).get("/api/admin/stats").status());
            assertEquals(0, calls.get(), "refused requests never reach the upstream");
            assertEquals(201, app.client().as(TestUser.of("ann").roles("admin")).get("/api/admin/stats").status());
            assertEquals("/internal/api/admin/stats", path, "the path goes after the upstream's own base path");
            assertNull(headers.get("X-Stamp"), "the filter is for the orders route only");
        }
    }

    @Test
    void aRouteThatDoesntSayWhoMayCallItStopsTheApp() {
        ConfigException e = assertThrows(ConfigException.class, () -> gateway(
            "marlin.gateway.routes.billing.path", "/api/billing/**", "marlin.gateway.routes.billing.to", upstreamUrl).close());
        assertEquals("Gateway route billing doesn't say who may call it, and routes are closed until they do. Add"
            + " marlin.gateway.routes.billing.access: public, authenticated, or roles or permissions, such as"
            + " `access: { roles: [admin] }`.", e.getMessage());
    }

    @Test
    void bodiesStreamBothWays() throws Exception {
        try (TestApp app = gateway()) {
            HttpClient http = HttpClient.newHttpClient();
            URI uri = URI.create("http://127.0.0.1:" + port(app) + "/api/orders/upload/big");
            HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(uri)
                .POST(HttpRequest.BodyPublishers.ofByteArray(BIG)).header("Content-Type", "application/octet-stream").build(),
                HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
            assertArrayEquals(BIG, body, "the upload arrives whole");
            assertArrayEquals(BIG, response.body(), "the download arrives whole");
            assertEquals(List.of(String.valueOf(BIG.length)), headers.get("Content-Length"));
        }
    }

    @Test
    void aBodyOverTheGatewaysLimitIs413() throws Exception {
        try (TestApp app = gateway("marlin.gateway.max-body-size", "1MB")) {
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create(app.url() + "/api/orders/upload")).POST(HttpRequest.BodyPublishers.ofByteArray(BIG)).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(413, response.statusCode(), response.body());
            assertTrue(response.body().contains("marlin.gateway.max-body-size"), response.body());
        }
    }

    @Test
    void aFilterCanAnswerWithoutTheUpstream() {
        try (TestApp app = gateway()) {
            TestResponse response = app.client().get("/api/orders/blocked");
            assertEquals(418, response.status());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void aPathMarlinRefusesIsRefusedBeforeGoingUpstream() {
        try (TestApp app = gateway()) {
            TestResponse response = app.client().get("/api/orders/%2e%2e/admin/stats");
            assertEquals(400, response.status());
            assertTrue(response.body().contains("'..' segment"), response.body());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void anUpstreamThatIsDownIs502AndASlowOneIs504() throws Exception {
        String down;
        try (ServerSocket socket = new ServerSocket(0)) {
            down = "http://127.0.0.1:" + socket.getLocalPort();
        }
        try (TestApp app = gateway("marlin.gateway.routes.orders.to", down, "marlin.gateway.routes.admin.timeout", "200ms")) {
            TestResponse refused = app.client().get("/api/orders/1");
            assertEquals(502, refused.status());
            assertTrue(refused.body().contains("The gateway couldn't reach orders."), refused.body());
            assertFalse(refused.body().contains(down), "callers aren't told where the services run");
            TestResponse slow = app.client().as(TestUser.of("ann").roles("admin")).get("/api/admin/slow");
            assertEquals(504, slow.status());
            assertTrue(slow.body().contains("admin didn't answer in time."), slow.body());
        }
    }

    @Test
    void aRefusedConnectionGoesToAnotherInstanceEvenForAPost() throws Exception {
        String down;
        try (ServerSocket socket = new ServerSocket(0)) {
            down = "http://127.0.0.1:" + socket.getLocalPort();
        }
        try (TestApp app = gateway("marlin.gateway.routes.orders.to", "orders",
            "marlin.discovery.services.orders[0]", down, "marlin.discovery.services.orders[1]", upstreamUrl)) {
            // Round-robin starts at each instance in turn; every call still arrives once, body and all.
            for (int i = 0; i < 4; i++) {
                TestResponse response = app.client().send("POST", "/api/orders/42/lines", "{\"n\":" + i + "}");
                assertEquals(201, response.status(), response.body());
                assertEquals("got {\"n\":" + i + "}", response.body());
            }
            assertEquals(4, calls.get(), "each POST reached the service once");
        }
        String other;
        try (ServerSocket socket = new ServerSocket(0)) {
            other = "http://127.0.0.1:" + socket.getLocalPort();
        }
        try (TestApp app = gateway("marlin.gateway.routes.orders.to", "orders",
            "marlin.discovery.services.orders[0]", down, "marlin.discovery.services.orders[1]", other)) {
            TestResponse refused = app.client().get("/api/orders/1");
            assertEquals(502, refused.status());
            assertTrue(refused.body().contains("The gateway couldn't reach orders."), refused.body());
        }
    }

    @Test
    void routesAreMatchedMostSpecificFirstAndStripKeepsTheRest() {
        assertEquals("/b/c", GatewayRoute.strip("/a/b/c", 1));
        assertEquals("/", GatewayRoute.strip("/a", 3));
        assertEquals("/c", GatewayRoute.strip("//a//b/c", 2));
        assertEquals(URI.create("http://h:1/base/x?y=1"), GatewayRoute.target(URI.create("http://h:1/base/"), "/x", "y=1"));
    }

    @Test
    void segmentsCanTakeAnyValueAndFixedOnesWin() {
        List<GatewayRoute> routes = GatewayRoute.fromConfig(routes("one", "/books/{id}", "mine", "/books/mine",
            "reviews", "/books/*/reviews/**", "rest", "/books/**"));
        java.util.function.Function<String, String> route = path -> routes.stream()
            .filter(r -> r.matches(dev.blackmarlin.core.http.HttpMethod.GET, path)).findFirst().map(GatewayRoute::name)
            .orElse("none");
        assertEquals("mine", route.apply("/books/mine"));
        assertEquals("one", route.apply("/books/7"));
        assertEquals("one", route.apply("/books/7/"));
        assertEquals("reviews", route.apply("/books/7/reviews"));
        assertEquals("reviews", route.apply("/books/7/reviews/3"));
        assertEquals("rest", route.apply("/books/7/pages"));
        assertEquals("rest", route.apply("/books"));
        assertEquals("none", route.apply("/authors/7"));

        var e = assertThrows(ConfigException.class, () -> GatewayRoute.fromConfig(routes("x", "/books/id{id}")));
        assertTrue(e.getMessage().contains("mixes text with a wildcard"), e.getMessage());

        var both = assertThrows(ConfigException.class,
            () -> GatewayRoute.fromConfig(routes("a", "/books/{id}", "b", "/books/*")));
        assertTrue(both.getMessage().contains("so one would never be used"), both.getMessage());
    }

    /** Config with a public route to http://a:1 for each name and path given. */
    private static dev.blackmarlin.core.config.Config routes(String... namesAndPaths) {
        List<String> args = new java.util.ArrayList<>();
        for (int i = 0; i < namesAndPaths.length; i += 2) {
            String p = "--marlin.gateway.routes." + namesAndPaths[i] + ".";
            args.add(p + "path=" + namesAndPaths[i + 1]);
            args.add(p + "access=public");
            args.add(p + "to=http://a:1");
        }
        return dev.blackmarlin.core.config.Config.load(args.toArray(String[]::new));
    }

    private static int port(TestApp app) {
        return URI.create(app.url()).getPort();
    }
}
