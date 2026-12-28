package dev.blackmarlin.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.query.QueryLog;
import dev.blackmarlin.testing.StubServer;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

class HttpTest {

    record Repo(String name, int stars) {
    }

    private final StubServer stub = StubServer.start();
    private final Http http = Http.builder().name("github").baseUrl(stub.url() + "/v1")
        .header("Accept", "application/json")
        .retry(new Retry(2, Duration.ofMillis(5), Duration.ofMillis(50)))
        .build();

    @AfterEach
    void stop() {
        http.close();
        stub.close();
    }

    @Test
    void getsJsonWithEncodedPathValuesAndQuery() {
        stub.on("GET", "/v1/repos/{owner}/{repo}").reply(200, Map.of("name", "hello", "stars", 42));

        Repo repo = http.get("/repos/{owner}/{repo}", "octo cat", "a/b")
            .query("tag", List.of("x", "y&z"))
            .query("missing", null)
            .json(Repo.class);

        assertEquals(new Repo("hello", 42), repo);
        StubServer.Request sent = stub.lastRequest();
        assertEquals("/v1/repos/octo%20cat/a%2Fb", sent.path(), "values can't change the URL's shape");
        assertEquals(List.of("x", "y&z"), sent.queryValues("tag"));
        assertTrue(sent.queryParam("missing").isEmpty());
        assertEquals("application/json", sent.header("Accept").orElseThrow());
    }

    @Test
    void callsCarryTheTraceTheyRunIn() throws Exception {
        stub.on("GET", "/v1/ping").reply(200, Map.of());
        var trace = dev.blackmarlin.core.tracing.TraceContext.continued(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", "rojo=1").orElseThrow();
        dev.blackmarlin.core.tracing.TraceContext.runIn(trace, () -> http.get("/ping").send());
        StubServer.Request sent = stub.lastRequest();
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-" + trace.spanId() + "-01", sent.header("traceparent").orElseThrow(),
            "this hop's span is the next one's parent");
        assertEquals("rojo=1", sent.header("tracestate").orElseThrow());

        http.get("/ping").send();
        assertTrue(stub.lastRequest().header("traceparent").isEmpty(), "outside traced work there's nothing to send");
    }

    @Test
    void decodesGenericTypes() {
        stub.on("GET", "/v1/repos").reply(200, List.of(Map.of("name", "a", "stars", 1), Map.of("name", "b", "stars", 2)));

        List<Repo> repos = http.get("/repos").json(new TypeReference<List<Repo>>() {});

        assertEquals(List.of(new Repo("a", 1), new Repo("b", 2)), repos);
    }

    @Test
    void sendsJsonAndForms() {
        stub.on("POST", "/v1/repos").reply(201, Map.of("name", "new", "stars", 0));
        stub.on("POST", "/v1/token").reply(200, Map.of("name", "t", "stars", 0));

        http.post("/repos").body(new Repo("new", 0)).json(Repo.class);
        assertEquals("application/json", stub.lastRequest().header("Content-Type").orElseThrow());
        assertEquals(new Repo("new", 0), stub.lastRequest().json(Repo.class));

        Map<String, Object> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("scope", "read write");
        form.put("skipped", null);
        http.post("/token").form(form).send();
        assertEquals("grant_type=client_credentials&scope=read%20write", stub.lastRequest().text());
        assertEquals("application/x-www-form-urlencoded", stub.lastRequest().header("Content-Type").orElseThrow());
    }

    @Test
    void anErrorStatusIsThrownWithWhatTheServiceSaid() {
        stub.on("GET", "/v1/repos/{owner}").replyText(404, "{\"message\":\"Not Found\"}", "application/json");

        var e = assertThrows(HttpCallException.Status.class, () -> http.get("/repos/{owner}", "nobody").json(Repo.class));

        assertEquals(404, e.status());
        assertTrue(e.isNotFound());
        assertEquals(502, e.responseStatus(), "a route that lets it through answers Bad Gateway");
        assertEquals("{\"message\":\"Not Found\"}", e.body());
        assertEquals("github", e.client());
        assertEquals(stub.url() + "/v1/repos/nobody", e.target());
        assertTrue(e.getMessage().contains("GET " + stub.url() + "/v1/repos/nobody answered 404"), e.getMessage());
        assertTrue(e.getMessage().contains("Check the path"), e.getMessage());
        assertEquals("The github service this API depends on failed. Try again later.", e.detail(),
            "callers aren't told what the other service said");
    }

    @Test
    void problemDocumentsAreParsed() {
        stub.on("POST", "/v1/charges").replyText(422, "{\"title\":\"Card declined\",\"status\":422}", "application/problem+json");

        var e = assertThrows(HttpCallException.Status.class, () -> http.post("/charges").body(Map.of()).send());

        assertEquals("Card declined", e.problem().orElseThrow().get("title"));
    }

    @Test
    void optionalIsEmptyOn404() {
        stub.on("GET", "/v1/repos/{name}").reply(404);

        assertEquals(Optional.empty(), http.get("/repos/{name}", "gone").optional(Repo.class));
    }

    @Test
    void safeCallsAreRetriedOnUnavailable() {
        stub.on("GET", "/v1/flaky").reply(503).reply(503).reply(200, Map.of("name", "ok", "stars", 1));

        assertEquals("ok", http.get("/flaky").json(Repo.class).name());
        assertEquals(3, stub.requests().size());
    }

    @Test
    void postIsNotRetriedWithoutAnIdempotencyKey() {
        stub.on("POST", "/v1/orders").reply(503).reply(201, Map.of("name", "o", "stars", 0));

        assertThrows(HttpCallException.Status.class, () -> http.post("/orders").body(Map.of()).send());
        assertEquals(1, stub.requests().size());

        stub.reset();
        stub.on("POST", "/v1/orders").reply(503).reply(201, Map.of("name", "o", "stars", 0));
        assertEquals(201, http.post("/orders").idempotencyKey("order-1").body(Map.of()).send().status());
        assertEquals(2, stub.requests().size());
        assertEquals("order-1", stub.lastRequest().header("Idempotency-Key").orElseThrow());
    }

    @Test
    void aLongRetryAfterEndsTheRetries() {
        stub.on("GET", "/v1/limited").reply(429).header("Retry-After", "120");

        var e = assertThrows(HttpCallException.Status.class, () -> http.get("/limited").send());

        assertEquals(1, stub.requests().size());
        assertEquals(Duration.ofSeconds(120), e.retryAfter().orElseThrow());
    }

    @Test
    void aShortRetryAfterIsWaitedFor() {
        stub.on("GET", "/v1/limited").reply(429).header("Retry-After", "0").reply(200, Map.of("name", "ok", "stars", 0));

        assertEquals(200, http.get("/limited").send().status());
        assertEquals(2, stub.requests().size());
    }

    @Test
    void aSlowServiceTimesOut() {
        stub.on("GET", "/v1/slow").reply(200, Map.of("name", "late", "stars", 0)).delay(Duration.ofSeconds(3));

        long began = System.nanoTime();
        var e = assertThrows(HttpCallException.Timeout.class,
            () -> http.get("/slow").timeout(Duration.ofMillis(200)).retry(Retry.none()).send());

        assertTrue(Duration.ofNanos(System.nanoTime() - began).toMillis() < 2500, "the timeout ends the call");
        assertEquals(504, e.responseStatus());
        assertTrue(e.getMessage().contains("didn't answer within 200 ms. Raise marlin.clients.github.timeout"), e.getMessage());
        assertEquals("The github service this API depends on didn't answer in time. Try again later.", e.detail());
    }

    @Test
    void aServiceThatIsntRunningIsUnreachable() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        try (Http down = Http.builder().name("orders").baseUrl("http://127.0.0.1:" + port)
            .retry(new Retry(1, Duration.ofMillis(1), Duration.ofMillis(5))).build()) {

            var e = assertThrows(HttpCallException.Unreachable.class, () -> down.post("/orders").body(Map.of()).send());

            assertTrue(e.getMessage().contains("Check marlin.clients.orders.url and that the service is running"), e.getMessage());
            assertEquals(502, e.responseStatus());
        }
    }

    @Test
    void anAnswerLargerThanTheLimitIsRefused() {
        stub.on("GET", "/v1/big").replyText(200, "x".repeat(4096), "text/plain");
        try (Http small = Http.builder().baseUrl(stub.url()).maxBody(1024).build()) {

            var e = assertThrows(HttpCallException.BadBody.class, () -> small.get("/v1/big").text());

            assertTrue(e.getMessage().contains("answered more than 1 KB. Call .stream() for large answers"), e.getMessage());
            try (InputStream in = small.get("/v1/big").stream()) {
                assertEquals(4096, in.readAllBytes().length, "stream() isn't limited");
            } catch (java.io.IOException io) {
                throw new AssertionError(io);
            }
        }
    }

    @Test
    void aBodyOfTheWrongShapeSaysWhatDidntFit() {
        stub.on("GET", "/v1/repo").replyText(200, "{\"name\":\"x\",\"stars\":\"many\"}", "application/json");

        var e = assertThrows(HttpCallException.BadBody.class, () -> http.get("/repo").json(Repo.class));

        assertTrue(e.getMessage().contains("answered 200, but the body isn't a Repo: stars must be a whole number"), e.getMessage());
    }

    @Test
    void interceptorsSeeEveryAttempt() {
        stub.on("GET", "/v1/signed").reply(503).reply(200, Map.of("name", "ok", "stars", 0));
        try (Http signed = Http.builder().baseUrl(stub.url() + "/v1")
            .retry(new Retry(1, Duration.ofMillis(1), Duration.ofMillis(5)))
            .intercept((request, chain) -> chain.proceed(request.header("X-Signature", "attempt-" + request.attempt())))
            .build()) {

            signed.get("/signed").send();

            assertEquals(List.of("attempt-0", "attempt-1"),
                stub.requests().stream().map(r -> r.header("X-Signature").orElseThrow()).toList());
        }
    }

    @Test
    void anInterceptorCanAnswer() {
        try (Http cached = Http.builder().baseUrl(stub.url()).intercept((request, chain) -> Response.json(new Repo("cached", 7))).build()) {
            assertEquals(new Repo("cached", 7), cached.get("/anything").json(Repo.class));
            assertTrue(stub.requests().isEmpty());
        }
    }

    @Test
    void credentials() {
        stub.on("GET", "/me").reply(200, Map.of("name", "me", "stars", 0));
        try (Http bearer = Http.builder().baseUrl(stub.url()).bearer("t0ken").build();
             Http basic = Http.builder().baseUrl(stub.url()).basic("ann", "s3cret").build()) {
            bearer.get("/me").send();
            assertEquals("Bearer t0ken", stub.lastRequest().header("Authorization").orElseThrow());
            basic.get("/me").send();
            assertEquals("Basic " + Base64.getEncoder().encodeToString("ann:s3cret".getBytes(StandardCharsets.UTF_8)),
                stub.lastRequest().header("Authorization").orElseThrow());
        }
    }

    @Test
    void callsAreRecordedWithoutTheirQueryString() {
        stub.on("GET", "/v1/search").reply(200, List.of());

        QueryLog log = QueryLog.capture(() -> http.get("/search").query("key", "secret").bytes());

        assertEquals(1, log.callCount());
        QueryLog.Call call = log.calls().getFirst();
        assertEquals("GET", call.method());
        assertEquals(stub.url() + "/v1/search", call.target());
        assertEquals(200, call.status());
        assertEquals(0, log.count(), "calls aren't SQL statements: @QueryBudget doesn't count them");
    }

    @Test
    void streamsAndBytes() throws Exception {
        stub.on("GET", "/file").replyText(200, "abc", "application/octet-stream");
        try (Http plain = Http.builder().baseUrl(stub.url()).build(); InputStream in = plain.get("/file").stream()) {
            assertArrayEquals("abc".getBytes(StandardCharsets.UTF_8), in.readAllBytes());
        }
    }

    @Test
    void fullUrlsAndMissingBase() {
        stub.on("GET", "/elsewhere").reply(200, Map.of("name", "e", "stars", 0));
        try (Http bare = Http.create()) {
            assertEquals("e", bare.get(stub.url() + "/elsewhere").json(Repo.class).name());
            var e = assertThrows(IllegalStateException.class, () -> bare.get("/relative").send());
            assertTrue(e.getMessage().contains("give the client one with Http.builder().baseUrl(...)"), e.getMessage());
        }
    }

    @Test
    void aMissingPathValueSaysHowToFillIt() {
        var e = assertThrows(IllegalStateException.class, () -> http.get("/repos/{owner}").send());
        assertTrue(e.getMessage().contains("call .path(\"owner\", value)"), e.getMessage());
    }

    @Test
    void settingsComeFromConfig() {
        stub.on("GET", "/v1/me").reply(200, Map.of("name", "me", "stars", 0));
        Config config = config("--marlin.clients.github.url=" + stub.url() + "/v1", "--marlin.clients.github.token=abc",
            "--marlin.clients.github.headers.X-Api-Version=2026-01-01", "--marlin.clients.github.timeout=3s");
        try (Http github = Http.fromConfig(config, "github")) {
            github.get("/me").send();
            assertEquals("Bearer abc", stub.lastRequest().header("Authorization").orElseThrow());
            assertEquals("2026-01-01", stub.lastRequest().header("X-Api-Version").orElseThrow());
            assertEquals("github", github.name());
        }
    }

    @Test
    void aFailingServiceNamesTheRetriesSettingOfItsClient() {
        stub.on("GET", "/down").reply(503);
        Config config = config("--marlin.clients.github.url=" + stub.url(), "--marlin.clients.github.retries=0");
        try (Http github = Http.fromConfig(config, "github")) {
            var e = assertThrows(HttpCallException.Status.class, () -> github.get("/down").send());
            assertTrue(e.getMessage().endsWith("(marlin.clients.github.retries)."), e.getMessage());
        }
        try (Http unnamed = Http.builder().baseUrl(stub.url()).build()) {
            var e = assertThrows(HttpCallException.Status.class, () -> unnamed.get("/down").retry(Retry.none()).send());
            assertTrue(e.getMessage().endsWith("(retry(...) on the Http builder)."), e.getMessage());
        }
    }

    @Test
    void aMissingUrlNamesTheKey() {
        var e = assertThrows(ConfigException.class, () -> Http.fromConfig(config(), "payments"));
        assertTrue(e.getMessage().contains("Set marlin.clients.payments.url in application.yml"), e.getMessage());
        assertTrue(e.getMessage().contains("${MARLIN_CLIENTS_PAYMENTS_URL:"), e.getMessage());
    }

    @Test
    void aBadUrlSaysWhatALooksLike() {
        var e = assertThrows(IllegalStateException.class, () -> Http.fromConfig(config("--marlin.clients.x.url=ftp://files"), "x"));
        assertTrue(e.getMessage().contains("marlin.clients.x.url must start with http:// or https://"), e.getMessage());
        assertFalse(e.getMessage().contains("null"));
    }

    private static Config config(String... args) {
        return Config.load(Path.of("build", "no-config"), args, Map.of(), HttpTest.class.getClassLoader());
    }

    private static byte[] gzip(String text) {
        var out = new java.io.ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(out)) {
            gz.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    @Test
    void gzippedAnswersAreAskedForAndUnpacked() throws Exception {
        String json = "{\"name\":\"hello\",\"stars\":42}";
        stub.on("GET", "/v1/repo").replyBytes(200, gzip(json), "application/json").header("Content-Encoding", "gzip");

        Response response = http.get("/repo").send();
        assertEquals("gzip", stub.lastRequest().header("Accept-Encoding").orElseThrow());
        assertEquals(json, response.text());
        assertTrue(response.header("Content-Encoding").isEmpty(), "the body is unpacked: " + response.headers());
        assertTrue(response.header("Content-Length").isEmpty(), response.headers().toString());
        assertEquals(new Repo("hello", 42), http.get("/repo").json(Repo.class));
        try (var in = http.get("/repo").stream()) {
            assertEquals(json, new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8), "streamed too");
        }
    }

    @Test
    void theSizeLimitAppliesToTheUnpackedAnswer() {
        stub.on("GET", "/v1/big").replyBytes(200, gzip("x".repeat(100_000)), "text/plain").header("Content-Encoding", "gzip");
        try (Http small = Http.builder().baseUrl(stub.url()).maxBody(4096).build()) {
            var e = assertThrows(HttpCallException.BadBody.class, () -> small.get("/v1/big").text());
            assertTrue(e.getMessage().contains("answered more than 4 KB"), e.getMessage());
        }
    }

    @Test
    void anAcceptEncodingOfYourOwnGetsTheBodyAsSent() {
        byte[] packed = gzip("raw");
        stub.on("GET", "/v1/raw").replyBytes(200, packed, "text/plain").header("Content-Encoding", "gzip");
        Response response = http.get("/raw").header("Accept-Encoding", "gzip").send();
        assertTrue(java.util.Arrays.equals(packed, response.bytes()));
        assertEquals("gzip", response.header("Content-Encoding").orElseThrow());

        stub.on("GET", "/v1/broken").replyBytes(200, "not gzip".getBytes(), "text/plain").header("Content-Encoding", "gzip");
        var e = assertThrows(HttpCallException.BadBody.class, () -> http.get("/broken").text());
        assertTrue(e.getMessage().contains("isn't valid gzip"), e.getMessage());
    }

    // ---- http:// calls go over Http1, which behaves as java.net.http did

    @Test
    void redirectsAreFollowedAsJavaNetHttpDoes() throws Exception {
        try (Http1Test.Upstream upstream = new Http1Test.Upstream((c, head) -> {
            if (head.startsWith("POST /old ")) {
                return "HTTP/1.1 302 Found\r\nLocation: /new\r\nContent-Length: 0\r\n\r\n";
            }
            if (head.startsWith("POST /keep ")) {
                return "HTTP/1.1 307 Temporary Redirect\r\nLocation: /kept\r\nContent-Length: 0\r\n\r\n";
            }
            if (head.startsWith("GET /loop")) {
                return "HTTP/1.1 301 Moved\r\nLocation: /loop\r\nContent-Length: 0\r\n\r\n";
            }
            String line = head.substring(0, head.indexOf("\r\n"));
            return "HTTP/1.1 200 OK\r\nContent-Length: " + line.length() + "\r\n\r\n" + line;
        }); Http plain = Http.builder().baseUrl(upstream.uri().toString()).build()) {
            assertEquals("GET /new HTTP/1.1", plain.post("/old").body(Map.of("a", 1)).send().text(),
                "a 302 turns a POST into a GET");
            assertEquals("POST /kept HTTP/1.1", plain.post("/keep").body(Map.of("a", 1)).send().text(), "a 307 keeps it");
            assertEquals("{\"a\":1}", upstream.bodies.get(upstream.bodies.size() - 1), "with its body");
            HttpCallException.Status looped = assertThrows(HttpCallException.Status.class,
                () -> plain.get("/loop").retry(Retry.none()).send());
            assertEquals(301, looped.status(), "after five hops, the redirect itself is the answer");
        }
    }

    @Test
    void headersTheClientWritesItselfAreRefusedWithTheFix() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> http.get("/repo").header("Host", "elsewhere").send());
        assertTrue(e.getMessage().contains("the HTTP client sets it itself. Remove it."), e.getMessage());
    }

    @Test
    void aPostAfterTheServiceClosedItsIdleConnectionGoesOnANewOne() throws Exception {
        // Each connection answers once and then closes without saying so, as a service's idle timeout does.
        try (Http1Test.Upstream upstream = new Http1Test.Upstream((c, head) ->
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok" + Http1Test.Upstream.CLOSE_AFTER); Http plain = Http.builder().baseUrl(upstream.uri().toString()).build()) {
            assertEquals("ok", plain.get("/first").send().text());
            Thread.sleep(200);   // the service has closed the connection by now
            assertEquals("ok", plain.post("/orders").body(Map.of("sku", "A-1")).send().text());
            assertEquals(2, upstream.heads.size(), "the POST was sent once, on a second connection");
        }
    }

    @Test
    void theTimeoutBoundsTheWholeAnswerNotEachRead() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (java.net.Socket socket = server.accept()) {
                    socket.getInputStream().read(new byte[4096]);
                    var out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    for (int i = 0; i < 20; i++) {
                        out.write('x');
                        out.flush();
                        Thread.sleep(100);   // each byte well inside the timeout, the whole answer not
                    }
                } catch (Exception ignored) {
                    // the client gave up
                }
            });
            try (Http plain = Http.builder().baseUrl("http://127.0.0.1:" + server.getLocalPort()).build()) {
                long began = System.nanoTime();
                assertThrows(HttpCallException.Timeout.class,
                    () -> plain.get("/drip").timeout(Duration.ofMillis(500)).retry(Retry.none()).send());
                assertTrue(Duration.ofNanos(System.nanoTime() - began).toMillis() < 1500, "ended at the timeout");
            }
        }
    }

    @Test
    void aStreamsTimeoutCoversOnlyTheWaitForItToBegin() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (java.net.Socket socket = server.accept()) {
                    socket.getInputStream().read(new byte[4096]);
                    var out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\na".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    Thread.sleep(800);   // longer than the timeout, after the answer began
                    out.write('b');
                    out.flush();
                    Thread.sleep(200);
                } catch (Exception ignored) {
                    // the client went away
                }
            });
            try (Http plain = Http.builder().baseUrl("http://127.0.0.1:" + server.getLocalPort()).build();
                 InputStream in = plain.get("/download").timeout(Duration.ofMillis(300)).retry(Retry.none()).stream()) {
                assertEquals("ab", new String(in.readAllBytes(), StandardCharsets.ISO_8859_1));
            }
        }
    }
}
