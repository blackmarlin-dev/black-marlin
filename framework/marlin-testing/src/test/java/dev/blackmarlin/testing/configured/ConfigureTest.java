package dev.blackmarlin.testing.configured;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.testing.TestApp;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Main's setup, such as middleware, reaches a test app through configure. */
class ConfigureTest {

    @Test
    void configureAddsWhatMainWould() {
        Middleware tag = (ctx, next) -> {
            ctx.header("X-Tag", "from-configure");
            next.run();
        };
        try (TestApp app = TestApp.builder(PingModule.class)
                .configure(marlin -> marlin.use(tag))
                .configure(marlin -> marlin.useInterceptor(invocation -> Map.of("wrapped", invocation.proceed())))
                .start()) {
            var response = app.client().get("/ping");
            assertEquals(200, response.status());
            assertEquals("from-configure", response.header("X-Tag").orElseThrow());
            assertTrue(response.body().contains("\"wrapped\""), response.body());
        }
    }

    @Test
    void withoutConfigureMainsSetupIsntThere() {
        try (TestApp app = TestApp.start(PingModule.class)) {
            var response = app.client().get("/ping");
            assertTrue(response.header("X-Tag").isEmpty());
            assertEquals("{\"reply\":\"pong\"}", response.body());
        }
    }
}
