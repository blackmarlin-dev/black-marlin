package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Routes that take an {@code EventStream} (ADR 0064), and the build errors for streams that can't work. */
class EventStreamsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.http.EventChannels;
        import dev.blackmarlin.core.http.EventStream;
        import dev.blackmarlin.validation.*;
        import java.util.*;
        """;

    /** An app with one controller {@code Live} whose body is {@code controllerBody}. */
    private static Compilation app(String controllerBody) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Live.class) public final class AppModule {}");
        sources.put("shop.Live", IMPORTS + "@Public @Controller(\"/live\")\npublic class Live {\n"
            + "    private final EventChannels channels;\n"
            + "    public Live(EventChannels channels) { this.channels = channels; }\n" + controllerBody + "\n}");
        return Compilation.compile(sources);
    }

    @Test
    void aStreamRouteBindsItsArgumentsFirstThenSendsEventsAsTheyHappen() throws Exception {
        Compilation c = app("""
                @Get("/orders/{shop}")
                public void orders(@Param String shop, @Query @Min(1) Integer every, EventStream stream) {
                    stream.subscribe("orders:" + shop);
                    stream.send("hello", shop + " every " + every);
                }

                @Post("/orders/{shop}")
                public void placed(@Param String shop) { channels.publish("orders:" + shop, "placed", Map.of("shop", shop)); }
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(".events(stream -> "), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"path\":\"/live/orders/{shop}\"") && metadata.contains("\"events\":true"), metadata);
        assertEquals(1, metadata.split("\"events\":true", -1).length - 1, "only the GET route streams: " + metadata);

        RunningApp running = Marlin.create(c.load("shop.AppModule"), "--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=jdk").listen();
        try {
            HttpClient http = HttpClient.newHttpClient();
            // A bad argument is a 400 before any stream opens.
            HttpResponse<String> bad = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/live/orders/north?every=0"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, bad.statusCode(), bad.body());

            HttpResponse<java.io.InputStream> stream = http.send(HttpRequest.newBuilder(
                URI.create(running.url() + "/live/orders/north?every=5")).build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            assertTrue(stream.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"), stream.headers().toString());
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                assertEquals("event: hello", nextData(lines));
                assertEquals("data: north every 5", lines.readLine());
                HttpResponse<String> placed = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/live/orders/north"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(204, placed.statusCode(), placed.body());
                assertEquals("event: placed", nextData(lines));
                assertEquals("data: {\"shop\":\"north\"}", lines.readLine());
            }
        } finally {
            running.stop();
        }
    }

    /** The next line that isn't a comment or blank. */
    private static String nextData(BufferedReader lines) throws java.io.IOException {
        String line;
        while ((line = lines.readLine()) != null) {
            if (!line.isEmpty() && !line.startsWith(":")) {
                return line;
            }
        }
        return null;
    }

    @Test
    void aStreamIsAGetRoute() {
        app("@Post(\"/feed\") public void feed(EventStream stream) {}")
            .assertError("POST /live/feed opens an event stream, but browsers' EventSource only sends GET.", "Make it a @Get route");
    }

    @Test
    void aStreamRouteReturnsNothing() {
        app("@Get(\"/feed\") public String feed(EventStream stream) { return \"x\"; }")
            .assertError("Live.feed opens an event stream, so its answer is the events it sends.", "Make it return void");
    }

    @Test
    void aRouteOpensOneStream() {
        app("@Get(\"/feed\") public void feed(EventStream one, EventStream two) {}")
            .assertError("Live.feed takes two EventStream parameters.", "remove the second");
    }

    @Test
    void aStreamAlwaysAnswers200() {
        app("@Get(\"/feed\") @Status(201) public void feed(EventStream stream) {}")
            .assertError("@Status on Live.feed has no effect: an event stream always answers 200.", "Remove @Status");
    }

    @Test
    void aStreamReadsNoBody() {
        app("record Filter(String tag) {}\n@Get(\"/feed\") public void feed(@Body Filter filter, EventStream stream) {}")
            .assertError("Live.feed opens an event stream, so it can't read a request body.", "@Param or @Query");
    }
}
