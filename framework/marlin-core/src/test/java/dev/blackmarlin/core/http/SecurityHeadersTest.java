package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecurityHeadersTest {

    private Config config(String... args) {
        return Config.load(Path.of("build/no-config-here"), args, Map.of(), getClass().getClassLoader());
    }

    private FakeExchange get(String path, ErrorHandler errorHandler, Config config) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/ok", List.of(), List.of(), ctx -> ctx.json(Map.of("ok", true)), "t", false));
        router.add(new Route(HttpMethod.GET, "/cached", List.of(), List.of(),
            ctx -> ctx.header("Cache-Control", "max-age=60").json(Map.of()), "t", false));
        router.add(new Route(HttpMethod.GET, "/override-boom", List.of(), List.of(), ctx -> {
            ctx.header("X-Content-Type-Options", "changed");
            ctx.header("x-frame-options", "SAMEORIGIN");
            ctx.header("X-Content-Type-Options", "changed again");
            throw new IllegalStateException("boom");
        }, "t", false));
        router.add(new Route(HttpMethod.GET, "/boom", List.of(), List.of(), ctx -> {
            ctx.header("X-Partial", "yes");
            throw new IllegalStateException("boom");
        }, "t", false));
        HttpPipeline pipeline = new HttpPipeline(router, List.of(SecurityHeaders.fromConfig(config).orElseThrow()),
            List.of(), errorHandler, config, false);
        FakeExchange exchange = new FakeExchange("GET", path, Map.of(), "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void everyResponseCarriesTheDefaults() {
        FakeExchange ok = get("/ok", null, config());
        SecurityHeaders.DEFAULTS.forEach((name, value) -> assertEquals(value, ok.headers.get(name), name));
        FakeExchange missing = get("/nope", null, config());
        assertEquals(404, missing.status);
        assertEquals("nosniff", missing.headers.get("X-Content-Type-Options"));
    }

    @Test
    void aHandlerCanOverrideOne() {
        assertEquals("max-age=60", get("/cached", null, config()).headers.get("Cache-Control"));
    }

    @Test
    void configChangesOrDropsHeaders() {
        FakeExchange ok = get("/ok", null, config("--marlin.security-headers.strict-transport-security=max-age=63072000; includeSubDomains",
            "--marlin.security-headers.x-frame-options=off"));
        assertEquals("max-age=63072000; includeSubDomains", ok.headers.get("Strict-Transport-Security"));
        assertFalse(ok.headers.containsKey("X-Frame-Options"));
        assertTrue(SecurityHeaders.fromConfig(config("--marlin.security-headers.enabled=false")).isEmpty());
    }

    @Test
    void anErrorHandlerResponseKeepsHeadersSetBeforeRouting() {
        FakeExchange handled = get("/boom", (error, ctx) -> ctx.status(503).json(Map.of("down", true)), config());
        assertEquals(503, handled.status);
        assertEquals("nosniff", handled.headers.get("X-Content-Type-Options"));
        assertEquals("application/json", handled.headers.get("Content-Type"));
        assertNull(handled.headers.get("X-Partial"), "headers the failed handler set are dropped");
    }

    @Test
    void anErrorHandlerResponsePutsBackHeadersTheFailedHandlerChanged() {
        FakeExchange handled = get("/override-boom", (error, ctx) -> ctx.status(503).json(Map.of("down", true)), config());
        assertEquals(503, handled.status);
        assertEquals("nosniff", handled.headers.get("X-Content-Type-Options"));
        assertEquals(SecurityHeaders.DEFAULTS.get("X-Frame-Options"), handled.headers.get("X-Frame-Options"));
        assertFalse(handled.headers.containsKey("x-frame-options"), "the other spelling the handler used is gone");
        SecurityHeaders.DEFAULTS.forEach((name, value) -> assertEquals(value, handled.headers.get(name), name));
    }
}
