package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigReloader;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What every HTTP engine must do, run once per engine by the subclasses below: requests and
 * responses arrive intact, health endpoints answer, and shutdown finishes requests in progress
 * before providers stop.
 */
abstract class EngineContract {

    /** The {@code marlin.server.engine} name under test. */
    abstract String engine();

    static final class Jdk extends EngineContract {
        @Override
        String engine() {
            return "jdk";
        }
    }

    static final class Helidon extends EngineContract {
        @Override
        String engine() {
            return "helidon";
        }
    }

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<RunningApp> started = new ArrayList<>();

    @AfterEach
    void stopAll() {
        started.forEach(RunningApp::stop);
    }

    MarlinApp app(String... args) {
        List<String> all = new ArrayList<>(List.of("--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=" + engine()));
        all.addAll(List.of(args));
        Config config = Config.load(Path.of("."), all.toArray(String[]::new), Map.of(), EngineContract.class.getClassLoader());
        return new MarlinApp(config);
    }

    private RunningApp listen(MarlinApp app) {
        RunningApp running = app.listen();
        started.add(running);
        return running;
    }

    @Test
    void aotTrainingAnswersRequestsOnAFreeLocalPortAndExits() {
        List<Integer> exits = new ArrayList<>();
        AotTraining.exit = exits::add;
        try {
            MarlinApp app = app("--marlin.aot.train=true");
            app.beforeListen("migrations", () -> {
                throw new AssertionError("training runs no startup tasks");
            });
            java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
            app.use((ctx, next) -> {
                requests.incrementAndGet();
                next.run();
            });

            assertEquals(null, app.listen(), "no server is left running");
            assertEquals(List.of(0), exits);
            assertEquals(AotTraining.REQUESTS, requests.get());
        } finally {
            AotTraining.exit = System::exit;
        }
    }

    private HttpResponse<String> get(RunningApp app, String path, String... headers) throws Exception {
        return send(app, "GET", path, null, headers);
    }

    record Fixed(String name, Health result) implements HealthCheck {
        @Override
        public Health check() {
            return result;
        }
    }

    static final class SlowHealth implements HealthCheck {
        @Override
        public Health check() throws Exception {
            Thread.sleep(5_000);
            return Health.up();
        }
    }

    /** Ignores interrupts, like a JDBC call blocked on the network. */
    static final class StubbornHealth implements HealthCheck {
        @Override
        public Health check() {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < end) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    // keeps going
                }
            }
            return Health.up();
        }
    }

    private HttpResponse<String> send(RunningApp app, String method, String path, String body, String... headers)
        throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(app.url() + path))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- requests and responses ----

    @Test
    void theSelectedEngineServesTheApp() {
        assertEquals(engine(), listen(app()).engine());
    }

    @Test
    void aPortInUseFailsStartupAndSaysWhatToChange() {
        RunningApp first = listen(app());
        java.io.UncheckedIOException e = assertThrows(java.io.UncheckedIOException.class,
            () -> listen(app("--marlin.server.port=" + first.port())));
        assertTrue(e.getMessage().startsWith("Cannot listen on 127.0.0.1:" + first.port() + ": another process is using it."
            + " Stop that process, or change marlin.server.port (MARLIN_SERVER_PORT)."), e.getMessage());
    }

    @Test
    void inDevATakenPortOfMarlinsRangeMovesToTheNextFreeOne() throws Exception {
        // A port of 6275-6298 that's free, with its next one free too, held here as another program would.
        int wanted = java.util.stream.IntStream.range(Marlin.DEFAULT_PORT, Marlin.LAST_PORT)
            .filter(p -> free(p) && free(p + 1)).findFirst().orElseThrow();
        try (java.net.ServerSocket taken = new java.net.ServerSocket(wanted, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
            RunningApp dev = listen(app("--profile=dev", "--marlin.server.port=" + wanted));
            assertEquals(wanted + 1, dev.port(), "the next free port of the range");
            assertThrows(java.io.UncheckedIOException.class, () -> listen(app("--marlin.server.port=" + wanted)),
                "outside dev the port never moves");
        }
    }

    private static boolean free(int port) {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    @Test
    void pathParamsQueryAndHeadersArriveDecoded() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.GET, "/users/{id}", List.of(), ctx -> ctx.text(
            ctx.pathParam("id") + "|" + ctx.query("q").orElse("-") + "|" + ctx.query("empty").orElse("-") + "|"
                + ctx.header("X-Trace").orElse("-") + "|" + ctx.method()), "test#users");
        RunningApp app = listen(marlin);

        HttpResponse<String> response = get(app, "/users/ada%20lovelace?q=caf%C3%A9+au+lait&empty=", "X-Trace", "abc-123");
        assertEquals(200, response.statusCode());
        assertEquals("ada lovelace|café au lait||abc-123|GET", response.body());
        assertEquals("x|-|-|-|GET", get(app, "/users/x").body());
    }

    @Test
    void theRawPathQueryEveryHeaderAndSetCookieLinesAreThereForAGateway() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.GET, "/files/{name}", List.of(), ctx -> {
            ctx.setCookieHeader("a=1; Path=/; Partitioned");
            ctx.setCookieHeader("b=2; Path=/");
            ctx.text(ctx.rawPath() + "|" + ctx.rawQuery() + "|" + ctx.headers("X-Tag") + "|"
                + ctx.headerNames().stream().anyMatch(name -> name.equalsIgnoreCase("X-Tag")));
        }, "test#files");
        RunningApp app = listen(marlin);

        HttpResponse<String> response = get(app, "/files/a%20b?q=caf%C3%A9", "X-Tag", "one", "X-Tag", "two");
        assertEquals("/files/a%20b|q=caf%C3%A9|[one, two]|true", response.body());
        assertEquals(List.of("a=1; Path=/; Partitioned", "b=2; Path=/"), response.headers().allValues("Set-Cookie"));
    }

    @Test
    void bodiesRoundTripIncludingLargeOnes() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.POST, "/echo", List.of(), ctx -> {
            ctx.status(201).header("X-Length", String.valueOf(ctx.bodyBytes().length));
            ctx.bytes(ctx.bodyBytes(), "application/octet-stream");
        }, "test#echo");
        marlin.route(HttpMethod.PUT, "/json", List.of(), ctx -> ctx.json(Map.of("got", ctx.bodyText())), "test#json");
        RunningApp app = listen(marlin);

        String big = "x".repeat(2 * 1024 * 1024);
        HttpResponse<String> echoed = send(app, "POST", "/echo", big);
        assertEquals(201, echoed.statusCode());
        assertEquals(String.valueOf(big.length()), echoed.headers().firstValue("X-Length").orElse(""));
        assertEquals(big, echoed.body());

        HttpResponse<String> json = send(app, "PUT", "/json", "héllo", "Content-Type", "text/plain; charset=utf-8");
        assertEquals("{\"got\":\"héllo\"}", json.body());
        assertTrue(json.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
    }

    // ---- compression (ADR 0052) ----

    private HttpResponse<byte[]> bytes(RunningApp app, String method, String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(app.url() + path)).method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String gunzip(byte[] body) throws java.io.IOException {
        try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(body))) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private MarlinApp compressing(String... args) {
        MarlinApp marlin = app(args);
        String big = "{\"orders\":[" + "{\"id\":1,\"status\":\"PAID\"},".repeat(200) + "{}]}";
        marlin.route(HttpMethod.GET, "/big", List.of(), ctx -> ctx.header("ETag", "\"v1\"").header("Vary", "Origin")
            .bytes(big.getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/json"), "test#big");
        marlin.route(HttpMethod.GET, "/small", List.of(), ctx -> ctx.json(Map.of("ok", true)), "test#small");
        marlin.route(HttpMethod.GET, "/cookie", List.of(), ctx -> {
            ctx.cookie(dev.blackmarlin.core.http.Cookie.of("session", "secret"));
            ctx.bytes(big.getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/json");
        }, "test#cookie");
        marlin.route(HttpMethod.GET, "/opted", List.of(), ctx -> ctx.noCompression()
            .bytes(big.getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/json"), "test#opted");
        marlin.route(HttpMethod.GET, "/image", List.of(), ctx -> ctx.bytes(new byte[4096], "image/png"), "test#image");
        marlin.route(HttpMethod.GET, "/stream", List.of(), ctx -> ctx.download(dev.blackmarlin.core.http.Download.stream(
            "text/plain", -1, out -> out.write(big.getBytes(java.nio.charset.StandardCharsets.UTF_8)))), "test#stream");
        return marlin;
    }

    @Test
    void compressionIsOffUnlessTurnedOn() throws Exception {
        RunningApp app = listen(compressing());
        HttpResponse<byte[]> response = bytes(app, "GET", "/big", "Accept-Encoding", "gzip");
        assertTrue(response.headers().firstValue("Content-Encoding").isEmpty(), response.headers().toString());
        assertEquals("\"v1\"", response.headers().firstValue("ETag").orElse(""));
        assertEquals("Origin", response.headers().firstValue("Vary").orElse(""));
    }

    @Test
    void compressionGzipsWhatTheClientAccepts() throws Exception {
        RunningApp app = listen(compressing("--marlin.server.compression.enabled=true"));
        String big = "{\"orders\":[" + "{\"id\":1,\"status\":\"PAID\"},".repeat(200) + "{}]}";

        HttpResponse<byte[]> gzipped = bytes(app, "GET", "/big", "Accept-Encoding", "br;q=1.0, gzip;q=0.8");
        assertEquals(200, gzipped.statusCode());
        assertEquals("gzip", gzipped.headers().firstValue("Content-Encoding").orElse(""));
        assertEquals("Origin, Accept-Encoding", gzipped.headers().firstValue("Vary").orElse(""));
        assertEquals("W/\"v1\"", gzipped.headers().firstValue("ETag").orElse(""), "a compressed body's ETag is weak");
        assertEquals(String.valueOf(gzipped.body().length), gzipped.headers().firstValue("Content-Length").orElse(""));
        assertTrue(gzipped.body().length < big.length() / 5, "smaller: " + gzipped.body().length);
        assertEquals(big, gunzip(gzipped.body()));

        HttpResponse<byte[]> plain = bytes(app, "GET", "/big");
        assertTrue(plain.headers().firstValue("Content-Encoding").isEmpty());
        assertEquals("Origin, Accept-Encoding", plain.headers().firstValue("Vary").orElse(""), "caches still key on it");
        assertEquals(big, new String(plain.body(), java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(bytes(app, "GET", "/big", "Accept-Encoding", "gzip;q=0, identity").headers().firstValue("Content-Encoding").isEmpty());

        for (String path : List.of("/small", "/cookie", "/opted", "/image", "/stream")) {
            HttpResponse<byte[]> response = bytes(app, "GET", path, "Accept-Encoding", "gzip");
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.headers().firstValue("Content-Encoding").isEmpty(), path + " " + response.headers());
        }
        HttpResponse<byte[]> head = bytes(app, "HEAD", "/big", "Accept-Encoding", "gzip");
        assertEquals(200, head.statusCode());
        assertEquals(0, head.body().length);
    }

    // ---- ETags (ADR 0043) ----

    /** Counts how often it's written as JSON, through its accessor. */
    public record Counted(String name) {
        static final java.util.concurrent.atomic.AtomicInteger WRITES = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public String name() {
            WRITES.incrementAndGet();
            return name;
        }
    }

    private MarlinApp tagging(String... args) {
        MarlinApp marlin = app(args);
        marlin.route(HttpMethod.GET, "/order", List.of(), ctx -> ctx.json(Map.of("id", 7, "status", "PAID")), "test#order");
        marlin.route(HttpMethod.POST, "/order", List.of(), ctx -> ctx.json(Map.of("id", 7)), "test#change");
        marlin.route(HttpMethod.GET, "/own", List.of(), ctx -> ctx.header("ETag", "\"mine\"").json(Map.of("id", 7)), "test#own");
        marlin.route(HttpMethod.GET, "/text", List.of(), ctx -> ctx.text("hello"), "test#text");
        marlin.route(HttpMethod.GET, "/missing", List.of(), ctx -> ctx.status(404).json(Map.of("id", 7)), "test#missing");
        Counted kept = new Counted("kept");
        marlin.route(HttpMethod.GET, "/versioned", List.of(), ctx -> {
            dev.blackmarlin.core.http.ETags.offer(kept, "products.7");
            ctx.json(kept);
        }, "test#versioned");
        marlin.route(HttpMethod.GET, "/copy", List.of(), ctx -> {
            dev.blackmarlin.core.http.ETags.offer(kept, "products.7");
            ctx.json(new Counted("kept"));
        }, "test#copy");
        String big = "{\"orders\":[" + "{\"id\":1,\"status\":\"PAID\"},".repeat(200) + "{}]}";
        marlin.route(HttpMethod.GET, "/big", List.of(), ctx -> ctx.bytes(big.getBytes(java.nio.charset.StandardCharsets.UTF_8),
            "application/json"), "test#big");
        return marlin;
    }

    @Test
    void jsonAnswersToGetCarryAnEtagAndUnchangedOnesAre304() throws Exception {
        RunningApp app = listen(tagging());
        HttpResponse<String> first = get(app, "/order");
        String etag = first.headers().firstValue("ETag").orElse("");
        assertTrue(etag.matches("\"[A-Za-z0-9_-]{22}\""), "a hash of the body: " + etag);
        assertEquals(etag, get(app, "/order").headers().firstValue("ETag").orElse(""), "the same body, the same ETag");

        HttpResponse<String> unchanged = get(app, "/order", "If-None-Match", etag);
        assertEquals(304, unchanged.statusCode());
        assertEquals("", unchanged.body());
        assertEquals(etag, unchanged.headers().firstValue("ETag").orElse(""));
        assertEquals(304, get(app, "/order", "If-None-Match", "\"other\", W/" + etag).statusCode(), "weak and listed match");
        assertEquals(304, send(app, "HEAD", "/order", null, "If-None-Match", etag).statusCode());
        HttpResponse<String> changed = get(app, "/order", "If-None-Match", "\"other\"");
        assertEquals(200, changed.statusCode());
        assertTrue(changed.body().contains("PAID"), changed.body());

        assertTrue(send(app, "POST", "/order", "", "If-None-Match", etag).headers().firstValue("ETag").isEmpty(), "only GET");
        assertTrue(get(app, "/text").headers().firstValue("ETag").isEmpty(), "only JSON");
        HttpResponse<String> missing = get(app, "/missing", "If-None-Match", "*");
        assertEquals(404, missing.statusCode(), "only a 200");
        assertTrue(missing.headers().firstValue("ETag").isEmpty());
        HttpResponse<String> own = get(app, "/own", "If-None-Match", "\"mine\"");
        assertEquals(304, own.statusCode(), "a handler's own ETag is kept, and compared");
        assertEquals("\"mine\"", own.headers().firstValue("ETag").orElse(""));
    }

    @Test
    void anOfferedVersionIsTheEtagAndA304SkipsWritingTheJson() throws Exception {
        RunningApp app = listen(tagging());
        Counted.WRITES.set(0);
        HttpResponse<String> first = get(app, "/versioned");
        assertEquals("\"vproducts.7\"", first.headers().firstValue("ETag").orElse(""));
        assertEquals("{\"name\":\"kept\"}", first.body());
        assertEquals(1, Counted.WRITES.get());
        HttpResponse<String> unchanged = get(app, "/versioned", "If-None-Match", "\"vproducts.7\"");
        assertEquals(304, unchanged.statusCode());
        assertEquals(1, Counted.WRITES.get(), "the 304 didn't write the value");
        // An equal value that isn't the offered one gets a hash.
        String copied = get(app, "/copy").headers().firstValue("ETag").orElse("");
        assertTrue(copied.matches("\"[A-Za-z0-9_-]{22}\""), copied);
        assertThrows(IllegalArgumentException.class, () -> dev.blackmarlin.core.http.ETags.offer("x", "has space"));
    }

    @Test
    void aCompressedBodyHasAWeakEtagThatStillMatches() throws Exception {
        RunningApp app = listen(tagging("--marlin.server.compression.enabled=true"));
        HttpResponse<byte[]> gzipped = bytes(app, "GET", "/big", "Accept-Encoding", "gzip");
        String etag = gzipped.headers().firstValue("ETag").orElse("");
        assertTrue(etag.startsWith("W/\""), etag);
        assertEquals(304, bytes(app, "GET", "/big", "Accept-Encoding", "gzip", "If-None-Match", etag).statusCode());
        assertEquals(304, bytes(app, "GET", "/big", "If-None-Match", etag).statusCode(), "the same data uncompressed");
    }

    @Test
    void etagsCanBeTurnedOff() throws Exception {
        RunningApp app = listen(tagging("--marlin.http.etags=false"));
        HttpResponse<String> response = get(app, "/order", "If-None-Match", "*");
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("ETag").isEmpty());
    }

    private static byte[] gzip(byte[] body) throws java.io.IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(out)) {
            gz.write(body);
        }
        return out.toByteArray();
    }

    private HttpResponse<String> post(RunningApp app, String path, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(app.url() + path))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private MarlinApp echoing(String... args) {
        MarlinApp marlin = app(args);
        marlin.route(HttpMethod.POST, "/echo", List.of(), ctx -> ctx.text(ctx.bodyText()), "test#echo");
        return marlin;
    }

    @Test
    void gzippedRequestBodiesAreRefusedUnlessTurnedOn() throws Exception {
        RunningApp app = listen(echoing());
        HttpResponse<String> refused = post(app, "/echo", gzip("hello".getBytes()), "Content-Encoding", "gzip");
        assertEquals(415, refused.statusCode(), refused.body());
        assertTrue(refused.body().contains("set marlin.server.compression.requests: true"), refused.body());
        assertEquals("plain", post(app, "/echo", "plain".getBytes()).body());
        assertEquals("plain", post(app, "/echo", "plain".getBytes(), "Content-Encoding", "identity").body());
    }

    @Test
    void gzippedRequestBodiesAreReadWithTheLimitOnTheirDecompressedSize() throws Exception {
        RunningApp app = listen(echoing("--marlin.server.compression.requests=true", "--marlin.server.max-body-size=4KB"));
        HttpResponse<String> read = post(app, "/echo", gzip("héllo".repeat(100).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            "Content-Encoding", "gzip", "Content-Type", "text/plain; charset=utf-8");
        assertEquals(200, read.statusCode(), read.body());
        assertEquals("héllo".repeat(100), read.body());

        byte[] bomb = gzip(new byte[1024 * 1024]);
        assertTrue(bomb.length < 4096, "small on the wire: " + bomb.length);
        assertEquals(413, post(app, "/echo", bomb, "Content-Encoding", "gzip").statusCode(), "a megabyte of zeros, unpacked, is past 4KB");

        HttpResponse<String> broken = post(app, "/echo", "not gzip at all".getBytes(), "Content-Encoding", "gzip");
        assertEquals(400, broken.statusCode(), broken.body());
        assertTrue(broken.body().contains("isn't valid gzip"), broken.body());
        assertEquals(415, post(app, "/echo", "x".getBytes(), "Content-Encoding", "br").statusCode());
    }

    @Test
    void largeDownloadsStreamAndRangesSeek() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("marlin-download", ".bin");
        byte[] bytes = new byte[8 * 1024 * 1024 + 3];
        new java.util.Random(7).nextBytes(bytes);
        java.nio.file.Files.write(file, bytes);
        try {
            MarlinApp marlin = app();
            marlin.route(HttpMethod.GET, "/file", List.of(), ctx -> ctx.download(
                dev.blackmarlin.core.http.Download.file(file).filename("data.bin")), "test#file");
            marlin.route(HttpMethod.GET, "/csv", List.of(), ctx -> ctx.download(dev.blackmarlin.core.http.Download.stream(
                "text/csv", -1, out -> {
                    for (int i = 0; i < 50_000; i++) {
                        out.write((i + ",row\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                })), "test#csv");
            RunningApp app = listen(marlin);

            HttpResponse<byte[]> whole = http.send(HttpRequest.newBuilder(URI.create(app.url() + "/file")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, whole.statusCode());
            assertEquals(String.valueOf(bytes.length), whole.headers().firstValue("Content-Length").orElse(""));
            assertTrue(java.util.Arrays.equals(bytes, whole.body()), "the file arrives intact");
            assertEquals("attachment; filename=\"data.bin\"; filename*=UTF-8''data.bin",
                whole.headers().firstValue("Content-Disposition").orElse(""));

            HttpResponse<byte[]> part = http.send(HttpRequest.newBuilder(URI.create(app.url() + "/file"))
                .header("Range", "bytes=1000-1999").build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, part.statusCode());
            assertEquals("bytes 1000-1999/" + bytes.length, part.headers().firstValue("Content-Range").orElse(""));
            assertTrue(java.util.Arrays.equals(java.util.Arrays.copyOfRange(bytes, 1000, 2000), part.body()));

            HttpResponse<String> csv = get(app, "/csv");
            assertEquals(200, csv.statusCode());
            assertEquals(50_000, csv.body().lines().count(), "a body of unknown size is sent chunked");

            HttpResponse<String> cached = get(app, "/file", "If-None-Match", whole.headers().firstValue("ETag").orElseThrow());
            assertEquals(304, cached.statusCode());
            assertEquals("", cached.body());
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    /** Reads lines from an event stream until one matches, failing after five seconds. */
    private static List<String> readUntil(java.util.Iterator<String> lines, java.util.function.Predicate<String> last)
        throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            List<String> read = new ArrayList<>();
            while (lines.hasNext()) {
                String line = lines.next();
                read.add(line);
                if (last.test(line)) {
                    return read;
                }
            }
            read.add("<end of stream>");
            return read;
        }).get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<java.util.stream.Stream<String>> openStream(RunningApp app, String path, String... headers)
        throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(app.url() + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofLines());
    }

    @Test
    void eventStreamsSendEachEventAsItHappensAndNoticeTheClientLeaving() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        MarlinApp marlin = app("--marlin.server.compression.enabled=true", "--marlin.server.compression.min-size=1",
            "--marlin.server.events.heartbeat=100ms");
        marlin.route(HttpMethod.GET, "/ticks", List.of(), ctx -> ctx.events(events -> {
            events.onClose(closed::countDown);
            events.send("first");
            events.send(dev.blackmarlin.core.http.ServerEvent.of(Map.of("n", 1)).name("tick").id("1"));
            while (events.isOpen()) {
                Thread.sleep(20);
            }
        }), "test#ticks");
        RunningApp app = listen(marlin);

        HttpResponse<java.util.stream.Stream<String>> response = openStream(app, "/ticks", "Accept-Encoding", "gzip");
        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream; charset=utf-8", response.headers().firstValue("Content-Type").orElse(""));
        assertTrue(response.headers().firstValue("Content-Encoding").isEmpty(), "event streams are never compressed");
        java.util.Iterator<String> lines = response.body().iterator();
        List<String> read = readUntil(lines, "data: {\"n\":1}"::equals).stream()
            .filter(l -> !l.isEmpty() && !l.equals(": keep-alive")).toList();
        assertEquals(List.of(": open", "data: first", "id: 1", "event: tick", "data: {\"n\":1}"), read,
            "each event arrives while the handler is still running");
        assertTrue(readUntil(lines, ": keep-alive"::equals).contains(": keep-alive"), "a heartbeat follows when there's nothing to send");

        response.body().close();
        assertTrue(closed.await(5, TimeUnit.SECONDS), "the stream closes once the client goes away");
    }

    @Test
    void publishedEventsReachSubscribedStreamsAndStoppingClosesThem() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.GET, "/live/{channel}", List.of(), ctx -> ctx.events(events -> {
            events.send("resumed", events.lastEventId().orElse("none"));
            events.subscribe(ctx.pathParam("channel"));
        }), "test#live");
        RunningApp app = listen(marlin);
        dev.blackmarlin.core.http.EventChannels channels = marlin.container().get(dev.blackmarlin.core.http.EventChannels.class);

        java.util.Iterator<String> orders = openStream(app, "/live/orders", "Last-Event-ID", "7").body().iterator();
        java.util.Iterator<String> stock = openStream(app, "/live/stock").body().iterator();
        assertTrue(readUntil(orders, "data: 7"::equals).contains("event: resumed"), "the route sees Last-Event-ID");
        readUntil(stock, "data: none"::equals);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((channels.subscribers("orders") < 1 || channels.subscribers("stock") < 1) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(2, channels.open());

        channels.publish("orders", "order.paid", Map.of("id", 3));
        channels.publish("stock", "low");
        assertEquals(List.of("event: order.paid", "data: {\"id\":3}"), readUntil(orders, l -> l.startsWith("data:")).stream()
            .filter(l -> !l.isEmpty()).toList(), "a channel's events reach only its subscribers");
        assertEquals(List.of("data: low"), readUntil(stock, l -> l.startsWith("data:")).stream().filter(l -> !l.isEmpty()).toList());

        long start = System.nanoTime();
        CompletableFuture<Void> stopping = CompletableFuture.runAsync(app::stop);
        assertEquals("<end of stream>", readUntil(orders, l -> false).getLast(), "stopping ends open streams");
        stopping.get(5, TimeUnit.SECONDS);
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "open streams don't hold up the shutdown grace period");
        assertEquals(0, channels.open());
    }

    @Test
    void aStoppingAppRefusesNewStreamsSoClientsReconnectElsewhere() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.GET, "/live", List.of(), ctx -> ctx.events(events -> events.subscribe("all")), "test#live");
        RunningApp app = listen(marlin);
        marlin.container().get(dev.blackmarlin.core.http.EventChannels.class).closeAll();
        HttpResponse<String> refused = get(app, "/live");
        assertEquals(503, refused.statusCode(), refused.body());
        assertEquals("1", refused.headers().firstValue("Retry-After").orElse(""));
    }

    @Test
    void multipartUploadsStreamToTemporaryFiles() throws Exception {
        MarlinApp marlin = app("--marlin.uploads.memory-threshold=16KB");
        marlin.route(HttpMethod.POST, "/upload", List.of(), ctx -> {
            var form = ctx.form();
            var file = form.file("data");
            byte[] bytes = file.bytes();
            ctx.text(form.text("title").orElse("-") + "|" + file.filename() + "|" + file.size() + "|"
                + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        }, "test#upload");
        RunningApp app = listen(marlin);

        byte[] content = new byte[3 * 1024 * 1024 + 11];
        new java.util.Random(11).nextBytes(content);
        String boundary = "engineBoundary" + System.nanoTime();
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nQuarterly\r\n--" + boundary
            + "\r\nContent-Disposition: form-data; name=\"data\"; filename=\"q4.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        body.writeBytes(content);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));

        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(app.url() + "/upload"))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(body.toByteArray()))).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        assertEquals("Quarterly|q4.bin|" + content.length + "|" + sha, response.body());
    }

    @Test
    void bodiesOverTheLimitAreRefusedWith413() throws Exception {
        MarlinApp marlin = app("--marlin.server.max-body-size=1MB");
        marlin.route(HttpMethod.POST, "/echo", List.of(), ctx -> ctx.text(String.valueOf(ctx.bodyBytes().length)), "test#echo");
        marlin.route(HttpMethod.POST, "/count", List.of(), ctx -> {
            try (java.io.InputStream in = ctx.bodyStream()) {
                ctx.text(String.valueOf(in.transferTo(java.io.OutputStream.nullOutputStream())));
            }
        }, "test#count");
        RunningApp app = listen(marlin);

        HttpResponse<String> declared = send(app, "POST", "/echo", "x".repeat(1024 * 1024 + 1));
        assertEquals(413, declared.statusCode());
        assertTrue(declared.body().contains("raise marlin.server.max-body-size"), declared.body());

        // No Content-Length: the body is counted as it's read.
        HttpResponse<String> chunked = http.send(HttpRequest.newBuilder(URI.create(app.url() + "/count"))
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(new byte[2 * 1024 * 1024])))
            .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(413, chunked.statusCode());

        assertEquals("1048576", send(app, "POST", "/count", "x".repeat(1024 * 1024)).body());
    }

    @Test
    void emptyResponsesAndErrorsKeepTheirStatus() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.DELETE, "/items/{id}", List.of(), Context::noContent, "test#delete");
        marlin.route(HttpMethod.GET, "/boom", List.of(), ctx -> {
            throw new IllegalStateException("kaboom");
        }, "test#boom");
        RunningApp app = listen(marlin);

        HttpResponse<String> deleted = send(app, "DELETE", "/items/7", null);
        assertEquals(204, deleted.statusCode());
        assertEquals("", deleted.body());

        HttpResponse<String> missing = get(app, "/nope");
        assertEquals(404, missing.statusCode());
        assertTrue(missing.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"), missing.headers().map().toString());

        assertEquals(500, get(app, "/boom").statusCode());
        assertEquals(405, send(app, "POST", "/items/7", "").statusCode());
    }

    @Test
    void severalCookiesAreSentAsSeparateHeadersAndCorsPreflightsAreAnswered() throws Exception {
        MarlinApp marlin = app("--marlin.cors.origins=https://app.example.com", "--marlin.cors.credentials=true");
        marlin.route(HttpMethod.POST, "/sign-in", List.of(), ctx -> {
            ctx.cookie(dev.blackmarlin.core.http.Cookie.of("session", "s1"));
            ctx.cookie(dev.blackmarlin.core.http.Cookie.of("theme", "dark").httpOnly(false));
            ctx.text(ctx.cookie("previous").orElse("-"));
        }, "test#signIn");
        RunningApp app = listen(marlin);

        HttpResponse<String> response = send(app, "POST", "/sign-in", "", "Cookie", "a=1; previous=p0",
            "Origin", "https://app.example.com");
        assertEquals("p0", response.body());
        assertEquals(List.of("session=s1; Path=/; Secure; HttpOnly; SameSite=Lax", "theme=dark; Path=/; Secure; SameSite=Lax"),
            response.headers().allValues("Set-Cookie"));
        assertEquals("https://app.example.com", response.headers().firstValue("Access-Control-Allow-Origin").orElse(null));

        HttpResponse<String> preflight = send(app, "OPTIONS", "/sign-in", null, "Origin", "https://app.example.com",
            "Access-Control-Request-Method", "POST");
        assertEquals(204, preflight.statusCode());
        assertEquals("true", preflight.headers().firstValue("Access-Control-Allow-Credentials").orElse(null));
    }

    @Test
    void theCallersAddressIsKnown() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.GET, "/ip", List.of(), ctx -> ctx.text(ctx.remoteAddress()), "test#ip");
        assertEquals("127.0.0.1", get(listen(marlin), "/ip").body());
    }

    @Test
    void behindATrustedProxyTheClientAddressComesFromXForwardedFor() throws Exception {
        MarlinApp marlin = app("--marlin.server.trusted-proxies=127.0.0.1");
        marlin.route(HttpMethod.GET, "/ip", List.of(), ctx -> ctx.text(ctx.clientAddress()), "test#ip");
        RunningApp app = listen(marlin);
        assertEquals("203.0.113.7", get(app, "/ip", "X-Forwarded-For", "6.6.6.6, 203.0.113.7").body());
        assertEquals("127.0.0.1", get(app, "/ip").body());

        MarlinApp untrusted = app();
        untrusted.route(HttpMethod.GET, "/ip", List.of(), ctx -> ctx.text(ctx.clientAddress()), "test#ip");
        assertEquals("127.0.0.1", get(listen(untrusted), "/ip", "X-Forwarded-For", "203.0.113.7").body(),
            "without trusted proxies anyone could claim any address");
    }

    @Test
    void securityHeadersAndRateLimitsReachTheClient() throws Exception {
        MarlinApp marlin = app();
        marlin.route(HttpMethod.POST, "/sign-in", List.of(), List.of(new dev.blackmarlin.core.http.RateLimitInterceptor(
                marlin::rateLimitStore, 2, java.time.Duration.ofMinutes(1), dev.blackmarlin.core.http.RateLimitInterceptor.By.IP)),
            ctx -> ctx.text("ok"), "test#signIn");
        RunningApp app = listen(marlin);

        HttpResponse<String> first = send(app, "POST", "/sign-in", "");
        assertEquals("nosniff", first.headers().firstValue("X-Content-Type-Options").orElse(null));
        assertEquals("no-store", first.headers().firstValue("Cache-Control").orElse(null));
        assertEquals("1", first.headers().firstValue("RateLimit-Remaining").orElse(null));
        send(app, "POST", "/sign-in", "");
        HttpResponse<String> refused = send(app, "POST", "/sign-in", "");
        assertEquals(429, refused.statusCode());
        assertTrue(refused.headers().firstValue("Retry-After").isPresent());
        assertEquals("DENY", refused.headers().firstValue("X-Frame-Options").orElse(null), "errors carry them too");
    }

    @Test
    void manyRequestsAtOnceAreServedInParallel() throws Exception {
        MarlinApp marlin = app();
        CountDownLatch all = new CountDownLatch(50);
        marlin.route(HttpMethod.GET, "/wait", List.of(), ctx -> {
            all.countDown();
            // Each request waits until all 50 are in progress, so this only passes in parallel.
            ctx.text(String.valueOf(all.await(10, TimeUnit.SECONDS)));
        }, "test#wait");
        RunningApp app = listen(marlin);

        List<CompletableFuture<HttpResponse<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            calls.add(http.sendAsync(HttpRequest.newBuilder(URI.create(app.url() + "/wait")).build(),
                HttpResponse.BodyHandlers.ofString()));
        }
        for (CompletableFuture<HttpResponse<String>> call : calls) {
            assertEquals("true", call.get(15, TimeUnit.SECONDS).body());
        }
    }

    @Test
    void stoppingWithIdleKeepAliveConnectionsDoesntWaitForTheGracePeriod() throws Exception {
        RunningApp app = listen(app("--marlin.server.shutdown-grace=10s"));
        assertEquals(200, get(app, "/health/live").statusCode());   // leaves a pooled keep-alive connection
        long start = System.nanoTime();
        app.stop();
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(ms < 3_000, "stop took " + ms + " ms with nothing in progress");
    }

    // ---- health and shutdown ----

    @Test
    void liveAndReadyAreUpWithoutChecks() throws Exception {
        RunningApp app = listen(app());
        assertEquals(200, get(app, "/health/live").statusCode());
        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals(200, ready.statusCode());
        assertEquals("{\"status\":\"UP\"}", ready.body());
        assertEquals("no-store", ready.headers().firstValue("Cache-Control").orElse(""));
        assertEquals(200, get(app, "/health").statusCode());
    }

    @Test
    void aDownCheckFailsReadinessButNotLiveness() throws Exception {
        MarlinApp marlin = app("--marlin.health.details=true");
        marlin.container().register(Fixed.class, new Fixed("broker", Health.down("broker unreachable")));
        marlin.container().register(Object.class, new Fixed("cache", Health.up().with("entries", 3)));
        RunningApp app = listen(marlin);

        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals(503, ready.statusCode());
        assertTrue(ready.body().startsWith("{\"status\":\"DOWN\",\"checks\":{"), ready.body());
        assertTrue(ready.body().contains("\"broker\":{\"status\":\"DOWN\",\"durationMs\":"), ready.body());
        assertTrue(ready.body().contains("\"reason\":\"broker unreachable\""), ready.body());
        assertTrue(ready.body().contains("\"entries\":3"), ready.body());
        assertEquals(503, get(app, "/health").statusCode());
        assertEquals(200, get(app, "/health/live").statusCode());
    }

    @Test
    void theConfigCheckJoinsHealthOnceAReloadChangesSomething(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), "shop:\n  name: north\n");
        Config config = Config.load(dir, new String[] {"--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=" + engine(), "--marlin.health.details=true", "--marlin.config.reload.watch=false"},
            Map.of(), EngineContract.class.getClassLoader());
        MarlinApp marlin = new MarlinApp(config);
        ConfigReloader reloader = marlin.container().get(ConfigReloader.class);
        RunningApp app = listen(marlin);
        assertFalse(get(app, "/health").body().contains("config"), "no reload yet, so no config check");

        Files.writeString(dir.resolve("config/application.yml"), "shop:\n  name: south\n");
        assertTrue(reloader.reload().applied());
        String health = get(app, "/health").body();
        assertTrue(health.contains("\"config\":{\"status\":\"UP\""), health);
        assertTrue(health.contains("\"restartRequired\":[\"shop.name\"]"), health);
        assertEquals(200, get(app, "/health/ready").statusCode());
    }

    @Test
    void detailsAreHiddenOutsideDevAndTest() throws Exception {
        MarlinApp marlin = app();
        marlin.container().register(Fixed.class, new Fixed("broker", Health.down("secret host db-7.internal")));
        RunningApp app = listen(marlin);
        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals("{\"status\":\"DOWN\",\"checks\":{\"broker\":{\"status\":\"DOWN\"}}}", ready.body());
    }

    @Test
    void aSlowCheckIsDownAfterTheTimeout() throws Exception {
        MarlinApp marlin = app("--marlin.health.details=true", "--marlin.health.timeout=200ms");
        marlin.container().register(SlowHealth.class, new SlowHealth());
        RunningApp app = listen(marlin);
        long start = System.nanoTime();
        HttpResponse<String> ready = get(app, "/health/ready");
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2), "answered without waiting for the check");
        assertEquals(503, ready.statusCode());
        assertTrue(ready.body().contains("\"slow\":{\"status\":\"DOWN\",\"reason\":\"timed out after 200 ms\"}"), ready.body());
    }

    @Test
    void aCheckThatIsStillRunningIsntStartedAgain() throws Exception {
        MarlinApp marlin = app("--marlin.health.details=true", "--marlin.health.timeout=200ms");
        marlin.container().register(StubbornHealth.class, new StubbornHealth());
        RunningApp app = listen(marlin);
        get(app, "/health/ready");
        HttpResponse<String> again = get(app, "/health/ready");
        assertTrue(again.body().contains("\"stubborn\":{\"status\":\"DOWN\",\"reason\":\"the previous check hasn't finished\"}"),
            again.body());
    }

    @Test
    void shutdownFinishesRequestsInProgressBeforeStoppingProviders() throws Exception {
        MarlinApp marlin = app("--marlin.server.shutdown-grace=5s");
        CountDownLatch handling = new CountDownLatch(1);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        marlin.route(HttpMethod.GET, "/slow", List.of(), ctx -> {
            handling.countDown();
            Thread.sleep(600);
            events.add("request finished");
            ctx.text("done");
        }, "test#slow");
        marlin.container().register(Lifecycle.class, new Lifecycle() {
            @Override
            public void onStop() {
                events.add("provider stopped");
            }
        });
        RunningApp app = listen(marlin);

        CompletableFuture<HttpResponse<String>> slow = http.sendAsync(
            HttpRequest.newBuilder(URI.create(app.url() + "/slow")).build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(handling.await(5, TimeUnit.SECONDS));
        app.stop();

        HttpResponse<String> response = slow.get(5, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("done", response.body());
        assertEquals(List.of("request finished", "provider stopped"), events);
        assertFalse(marlin.ready());
    }

    @Test
    void readinessGoesDownWhileDraining() throws Exception {
        MarlinApp marlin = app("--marlin.server.drain-delay=800ms");
        RunningApp app = listen(marlin);
        assertTrue(marlin.ready());
        Thread stopper = Thread.ofVirtual().start(app::stop);
        Thread.sleep(200);
        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals(503, ready.statusCode());
        assertEquals("{\"status\":\"DOWN\",\"reason\":\"shutting down\"}", ready.body());
        assertEquals(200, get(app, "/health/live").statusCode());
        stopper.join();
    }

    @Test
    void startupTasksRunBeforeListeningAndCanStopTheStart() {
        List<String> ran = new ArrayList<>();
        MarlinApp ok = app();
        ok.beforeListen("first", () -> ran.add("first")).beforeListen("second", () -> ran.add("second"));
        listen(ok);
        assertEquals(List.of("first", "second"), ran);

        MarlinApp failing = app();
        failing.beforeListen("migrations", () -> {
            throw new IllegalStateException("Migrations failed. Start the database.");
        });
        IllegalStateException e = assertThrows(IllegalStateException.class, failing::listen);
        assertEquals("Migrations failed. Start the database.", e.getMessage());

        MarlinApp checked = app();
        checked.beforeListen("warm-up", () -> {
            throw new java.io.IOException("cache file missing");
        });
        e = assertThrows(IllegalStateException.class, checked::listen);
        assertEquals("Startup task 'warm-up' failed: cache file missing", e.getMessage());
    }

    @Test
    void tasksAfterListeningSeeThePortAndCanStopTheApp() throws Exception {
        MarlinApp marlin = app();
        List<Integer> ports = new ArrayList<>();
        List<Integer> readyAnswers = new ArrayList<>();
        marlin.afterListen("registry", running -> {
            ports.add(running.port());
            try {
                readyAnswers.add(get(running, "/health/ready").statusCode());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        RunningApp app = listen(marlin);
        assertEquals(List.of(app.port()), ports);
        assertEquals(List.of(200), readyAnswers, "the app is ready when the task runs");

        MarlinApp failing = app();
        failing.afterListen("registry", running -> {
            throw new IllegalStateException("Couldn't register. Start the registry.");
        });
        IllegalStateException e = assertThrows(IllegalStateException.class, failing::listen);
        assertEquals("Couldn't register. Start the registry.", e.getMessage());
        assertFalse(failing.ready(), "the app stopped");
    }

    @Test
    void shutdownTasksRunWhenReadinessGoesDownAndRequestsAreStillServed() {
        MarlinApp marlin = app("--marlin.server.drain-delay=200ms");
        java.util.concurrent.atomic.AtomicReference<RunningApp> running = new java.util.concurrent.atomic.AtomicReference<>();
        List<String> seen = new ArrayList<>();
        marlin.onShutdown("broken", () -> {
            throw new IllegalStateException("a failing task doesn't stop the shutdown");
        });
        marlin.onShutdown("registry", () -> {
            try {
                seen.add("ready " + get(running.get(), "/health/ready").statusCode());
                seen.add("live " + get(running.get(), "/health/live").statusCode());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        running.set(listen(marlin));
        running.get().stop();
        assertEquals(List.of("ready 503", "live 200"), seen);
    }
}
