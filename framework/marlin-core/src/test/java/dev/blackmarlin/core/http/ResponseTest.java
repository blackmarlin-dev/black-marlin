package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code Response<T>} (ADR 0075): what each factory answers, and how a route sends one. */
class ResponseTest {

    record Imported(int count) {}

    @Test
    void factoriesNameTheCommonAnswers() {
        assertEquals(200, Response.ok(new Imported(1)).status());
        Response<Imported> created = Response.created(new Imported(1), "/imports/7");
        assertEquals(201, created.status());
        assertEquals(List.of(Map.entry("Location", "/imports/7")), created.headers());
        assertEquals(202, Response.accepted(new Imported(1)).status());
        assertEquals(204, Response.noContent().status());
        assertNull(Response.noContent().body());
        assertEquals(303, Response.seeOther("/done").status());
        assertTrue(Response.redirect("/home").headers().contains(Map.entry("Cache-Control", "no-store")));
    }

    @Test
    void withersReturnANewResponse() {
        Response<Imported> plain = Response.ok(new Imported(3));
        Response<Imported> tagged = plain.eTag("v3").cacheControl("max-age=60").header("X-Imported", "3");
        assertTrue(plain.headers().isEmpty(), "the original is unchanged");
        assertEquals(List.of(Map.entry("ETag", "\"v3\""), Map.entry("Cache-Control", "max-age=60"),
            Map.entry("X-Imported", "3")), tagged.headers());
        assertEquals("W/\"v3\"", Response.ok(1).eTag("W/\"v3\"").headers().getFirst().getValue(), "weak tags are kept");
    }

    @Test
    void aWrongStatusOrHeaderNamesTheFix() {
        IllegalArgumentException code = assertThrows(IllegalArgumentException.class, () -> Response.status(1000, "x"));
        assertEquals("Response.status(1000, ...) isn't an HTTP status. Use a code from 100 to 599, such as 200 or 202.",
            code.getMessage());
        IllegalArgumentException body = assertThrows(IllegalArgumentException.class, () -> Response.status(204, "x"));
        assertTrue(body.getMessage().contains("Use Response.noContent()"), body.getMessage());
        IllegalArgumentException cookie = assertThrows(IllegalArgumentException.class,
            () -> Response.ok(1).header("set-cookie", "a=b"));
        assertTrue(cookie.getMessage().contains(".cookie(new Cookie(...))"), cookie.getMessage());
    }

    @Test
    void aRouteSendsTheStatusHeadersAndBody() {
        FakeExchange accepted = send(ctx -> ctx.respond(Response.accepted(new Imported(40)).location("/imports/9")));
        assertEquals(202, accepted.status);
        assertEquals("/imports/9", accepted.headers.get("Location"));
        assertEquals("{\"count\":40}", accepted.bodyText());
        assertTrue(accepted.headers.get("Content-Type").startsWith("application/json"), accepted.headers.toString());

        FakeExchange none = send(ctx -> ctx.respond(Response.noContent()));
        assertEquals(204, none.status);
        assertEquals("", none.bodyText());

        FakeExchange moved = send(ctx -> ctx.respond(Response.seeOther("/imports")));
        assertEquals(303, moved.status);
        assertEquals("/imports", moved.headers.get("Location"));
    }

    @Test
    void aStatusTheRouteDoesntListIsWarnedInDevAndTestOnly() throws Exception {
        List<Boolean> warned = new ArrayList<>();
        List<String> messages = new ArrayList<>();
        Handler handler = ctx -> {
            ctx.respond(Response.accepted(new Imported(1)));
            warned.add(ResponseStatuses.check(ctx, 202, "Imports.run", 200));
            warned.add(ResponseStatuses.check(ctx, 202, "Imports.run", 200));
            warned.add(ResponseStatuses.check(ctx, 200, "Imports.listed", 200, 202));
            messages.add(ResponseStatuses.message(ctx, 202, "Imports.run", 200));
        };
        send(handler, "--profile=dev");
        assertEquals(List.of(true, false, false), warned, "once per route and status, and never for a listed one");
        assertEquals("POST /imports answered 202, which Imports.run's @Status doesn't list (it lists 200), so OpenAPI and"
            + " the TypeScript client don't know about it. Add @Status({200, 202}) to Imports.run.", messages.getFirst());

        warned.clear();
        Handler prod = ctx -> {
            ctx.respond(Response.accepted(new Imported(1)));
            warned.add(ResponseStatuses.check(ctx, 202, "Imports.prod", 200));
        };
        send(prod);
        assertFalse(warned.getFirst(), "production doesn't check");
    }

    private static FakeExchange send(Handler handler, String... args) {
        Router router = new Router();
        router.add(new Route(HttpMethod.POST, "/imports", List.of(), handler, "test", false));
        Config config = Config.load(withProfiles(), args, Map.of(), ResponseTest.class.getClassLoader());
        HttpPipeline pipeline = new HttpPipeline(router, List.of(), List.of(), null, config, false);
        FakeExchange exchange = new FakeExchange("POST", "/imports", Map.of(), "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static Path withProfiles() {
        try {
            Path dir = Files.createTempDirectory("marlin-response");
            Path config = Files.createDirectories(dir.resolve("config"));
            Files.writeString(config.resolve("application-dev.yml"), "marlin: {}\n");
            return dir;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
