package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CorsTest {

    private static final Middleware DENY_ALL = (ctx, next) -> {
        throw HttpStatusException.unauthorized("Sign in first");
    };

    private static Config config(String... args) {
        return Config.load(Path.of("build/no-config-here"), args, Map.of(), CorsTest.class.getClassLoader());
    }

    private static HttpPipeline pipeline(Cors cors, Middleware... routeMiddleware) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/orders", List.of(routeMiddleware), ctx -> ctx.json(List.of()), "test", false));
        router.add(new Route(HttpMethod.POST, "/orders", List.of(routeMiddleware), ctx -> ctx.status(201).json(Map.of()),
            "test", false));
        return new HttpPipeline(router, List.of(cors), null, config(), false);
    }

    private static FakeExchange send(HttpPipeline pipeline, String method, Map<String, String> headers) {
        FakeExchange exchange = new FakeExchange(method, "/orders", headers, "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void answersPreflightsBeforeAccessChecks() {
        HttpPipeline pipeline = pipeline(Cors.builder().allowOrigins("https://app.example.com").allowCredentials(true).build(),
            DENY_ALL);
        FakeExchange preflight = send(pipeline, "OPTIONS", Map.of("Origin", "https://app.example.com",
            "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "content-type, x-csrf-token"));
        assertEquals(204, preflight.status);
        assertEquals("https://app.example.com", preflight.headers.get("Access-Control-Allow-Origin"));
        assertEquals("true", preflight.headers.get("Access-Control-Allow-Credentials"));
        assertTrue(preflight.headers.get("Access-Control-Allow-Headers").contains("X-CSRF-Token"));
        assertEquals("600", preflight.headers.get("Access-Control-Max-Age"));
        assertEquals("Origin, Access-Control-Request-Method, Access-Control-Request-Headers", preflight.headers.get("Vary"));
    }

    @Test
    void errorsCarryTheHeadersSoBrowsersCanReadThem() {
        HttpPipeline pipeline = pipeline(Cors.builder().allowOrigins("https://app.example.com").build(), DENY_ALL);
        FakeExchange denied = send(pipeline, "GET", Map.of("Origin", "https://app.example.com"));
        assertEquals(401, denied.status);
        assertEquals("https://app.example.com", denied.headers.get("Access-Control-Allow-Origin"));
        assertEquals("X-Request-Id, Location, Retry-After, RateLimit-Limit, RateLimit-Remaining, RateLimit-Reset, Idempotent-Replayed, WWW-Authenticate, Marlin-Api", denied.headers.get("Access-Control-Expose-Headers"));
        assertNull(denied.headers.get("Access-Control-Allow-Credentials"));
    }

    @Test
    void otherOriginsGetNoHeadersAndTheirPreflightsA403() {
        HttpPipeline pipeline = pipeline(Cors.builder().allowOrigins("https://app.example.com").build());
        FakeExchange simple = send(pipeline, "GET", Map.of("Origin", "https://evil.example"));
        assertEquals(200, simple.status);
        assertNull(simple.headers.get("Access-Control-Allow-Origin"));
        assertEquals("Origin", simple.headers.get("Vary"));
        FakeExchange preflight = send(pipeline, "OPTIONS", Map.of("Origin", "https://evil.example",
            "Access-Control-Request-Method", "POST"));
        assertEquals(403, preflight.status);
        assertTrue(preflight.bodyText().contains("Add it to marlin.cors.origins"), preflight.bodyText());
        assertNull(preflight.headers.get("Access-Control-Allow-Origin"));
    }

    @Test
    void wildcardsMatchSubdomainsOnly() {
        Cors cors = Cors.builder().allowOrigins("https://*.preview.example.com", "http://localhost:5173").build();
        assertTrue(cors.allows("https://pr-12.preview.example.com"));
        assertTrue(!cors.allows("https://a.b.preview.example.com"), "one label only, as tenants' hosts have (ADR 0077)");
        assertTrue(cors.allows("HTTP://LOCALHOST:5173"));
        assertTrue(!cors.allows("https://preview.example.com"));
        assertTrue(!cors.allows("http://pr-12.preview.example.com"));
        assertTrue(!cors.allows("https://pr-12.preview.example.com.evil.example"));
        assertTrue(!cors.allows("https://evilpreview.example.com"));
        assertTrue(!cors.allows("http://localhost:3000"));
    }

    @Test
    void anyOriginAnswersStar() {
        HttpPipeline pipeline = pipeline(Cors.builder().allowOrigins("*").build());
        FakeExchange response = send(pipeline, "GET", Map.of("Origin", "https://anywhere.example"));
        assertEquals("*", response.headers.get("Access-Control-Allow-Origin"));
        assertNull(response.headers.get("Vary"));
    }

    @Test
    void refusesOriginsThatCantMatch() {
        assertMessage("Origins have no path: use https://app.example.com.",
            () -> Cors.builder().allowOrigins("https://app.example.com/").build());
        assertMessage("such as https://app.example.com", () -> Cors.builder().allowOrigins("app.example.com").build());
        assertMessage("allowing it allows all of them", () -> Cors.builder().allowOrigins("null").build());
        assertMessage("can't allow credentials for every origin",
            () -> Cors.builder().allowOrigins("*").allowCredentials(true).build());
        assertMessage("set marlin.cors.origins", () -> Cors.builder().build());
    }

    @Test
    void readsConfig() {
        assertTrue(Cors.fromConfig(config()).isEmpty());
        Cors cors = Cors.fromConfig(config("--marlin.cors.origins=https://a.example.com, https://b.example.com",
            "--marlin.cors.credentials=true", "--marlin.cors.max-age=1h")).orElseThrow();
        assertTrue(cors.allows("https://b.example.com"));
        HttpPipeline pipeline = pipeline(cors);
        FakeExchange preflight = send(pipeline, "OPTIONS", Map.of("Origin", "https://a.example.com",
            "Access-Control-Request-Method", "GET"));
        assertEquals("3600", preflight.headers.get("Access-Control-Max-Age"));
        assertEquals("true", preflight.headers.get("Access-Control-Allow-Credentials"));
    }

    private static void assertMessage(String expected, org.junit.jupiter.api.function.Executable build) {
        IllegalStateException e = assertThrows(IllegalStateException.class, build);
        assertTrue(e.getMessage().contains(expected), e.getMessage());
    }
}
