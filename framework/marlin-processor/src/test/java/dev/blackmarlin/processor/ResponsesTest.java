package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Routes that return {@code Response<T>} (ADR 0075), and the build errors and warnings for them. */
class ResponsesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.async.Promise;
        import dev.blackmarlin.core.http.*;
        import java.util.*;
        """;

    /** An app with one controller {@code Imports} whose body is {@code controllerBody}. */
    private static Compilation app(String controllerBody) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Imports.class) public final class AppModule {}");
        sources.put("shop.Result", IMPORTS + "public record Result(int count, String state) {}");
        sources.put("shop.Imports", IMPORTS + "@Public @Controller(\"/imports\")\npublic class Imports {\n"
            + controllerBody + "\n}");
        return Compilation.compile(sources);
    }

    @Test
    void aRouteChoosesItsStatusAndTheContractListsEachOne() throws Exception {
        Compilation c = app("""
                @Post("/{count}")
                @Status({200, 202})
                public Response<Result> run(@Param int count) {
                    if (count <= 20) {
                        return Response.ok(new Result(count, "done"));
                    }
                    return Response.accepted(new Result(count, "queued")).location("/imports/7");
                }

                @Get("/later")
                public Promise<Response<Result>> later() {
                    return Promise.resolve(Response.ok(new Result(1, "done")).eTag("v1"));
                }

                @Delete("/{count}")
                public Response<Void> clear(@Param int count) {
                    return Response.noContent();
                }
            """);
        c.assertSucceeded();
        assertTrue(c.warnings().isEmpty(), c.warnings().toString());
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(".respond(result, \"Imports.run\", 200, 202);"), wiring);
        assertTrue(wiring.contains(".respond(result, \"Imports.clear\", 204);"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"returns\":\"shop.Result\",\"status\":200,\"statuses\":[200, 202],\"response\":true"),
            metadata);
        assertTrue(metadata.contains("\"returns\":null,\"status\":204,\"statuses\":[204],\"response\":true"), metadata);
        assertTrue(metadata.contains("\"shop.Result\":["), "the body's record is in the schemas: " + metadata);

        RunningApp running = Marlin.create(c.load("shop.AppModule"), "--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=jdk").listen();
        try {
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> small = post(http, running.url() + "/imports/5");
            assertEquals(200, small.statusCode(), small.body());
            assertEquals("{\"count\":5,\"state\":\"done\"}", small.body());
            HttpResponse<String> large = post(http, running.url() + "/imports/50");
            assertEquals(202, large.statusCode(), large.body());
            assertEquals("/imports/7", large.headers().firstValue("location").orElse(""));
            HttpResponse<String> later = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/imports/later")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, later.statusCode(), later.body());
            assertEquals("\"v1\"", later.headers().firstValue("etag").orElse(""), "the route's ETag is kept");
            HttpResponse<String> cleared = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/imports/5"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, cleared.statusCode(), cleared.body());
        } finally {
            running.stop();
        }
    }

    private static HttpResponse<String> post(HttpClient http, String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody()).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aResponseWithoutABodyTypeFailsTheBuild() {
        app("""
                @SuppressWarnings("rawtypes")
                @Get("/raw") public Response raw() { return Response.ok(1); }
            """).assertError("Imports.raw returns", "without a body type", "such as Response<Bookmark>, or Response<Void>");
        app("""
                @Get("/any") public Response<?> any() { return Response.ok(1); }
            """).assertError("Imports.any returns Response<?> without a body type");
    }

    @Test
    void aBodyThatSendsItselfIsReturnedOnItsOwn() {
        app("""
                @Get("/page") public Response<View> page() { return Response.ok(View.of("page")); }
            """).assertError("Imports.page returns Response<View>, but a View sends itself", "ctx.status(...).render(view)");
    }

    @Test
    void statusListsAreCheckedAtBuildTime() {
        app("""
                @Status({}) @Post("/none") public void none() {}
            """).assertError("@Status on Imports.none lists no status.");
        app("""
                @Status(1000) @Post("/big") public void big() {}
            """).assertError("@Status on Imports.big lists 1000, which isn't an HTTP status. Use codes from 100 to 599");
        app("""
                @Status({200, 200}) @Post("/twice") public Response<Result> twice() { return Response.ok(null); }
            """).assertError("@Status on Imports.twice lists 200 twice.");
    }

    @Test
    void anErrorStatusIsThrownNotListed() {
        Compilation c = app("""
                @Status({200, 404}) @Get("/{id}") public Response<Result> find(@Param int id) {
                    return Response.ok(new Result(id, "done"));
                }
            """);
        c.assertSucceeded();
        c.assertWarning("@Status on Imports.find lists 404, an error. Throw it instead, as new HttpStatusException(404,");
    }

    @Test
    void severalStatusesNeedAResponseToChooseFrom() {
        Compilation c = app("""
                @Status({201, 202}) @Post("/plain") public Result plain() { return new Result(1, "done"); }
            """);
        c.assertSucceeded();
        c.assertWarning("@Status on Imports.plain lists 2 statuses, but the method returns Result, so it always answers 201."
            + " Return Response<Result> to choose the status as it runs, or list one status.");
    }
}
