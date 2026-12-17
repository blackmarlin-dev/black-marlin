package dev.blackmarlin.testing;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.RunningApp;

/**
 * Starts an app on a free port with the {@code test} profile, for HTTP-level tests:
 *
 * <pre>{@code
 * try (var app = TestApp.start(AppModule.class)) {
 *     var response = app.client().get("/users");
 *     assertEquals(200, response.status());
 * }
 * }</pre>
 *
 * <p>A JUnit 5 extension ({@code @MarlinTest}) with injection and Dev Services is planned.
 */
public final class TestApp implements AutoCloseable {

    private final RunningApp running;
    private final TestClient client;
    private final MarlinApp app;

    private TestApp(MarlinApp app) {
        this.app = app;
        this.running = app.listen(0);
        this.client = new TestClient(running.url());
    }

    /** Starts the root module with the {@code test} profile plus any extra profiles. */
    public static TestApp start(Class<?> rootModule, String... extraProfiles) {
        String profiles = extraProfiles.length == 0 ? "test" : "test," + String.join(",", extraProfiles);
        return new TestApp(Marlin.create(rootModule, "--profile=" + profiles));
    }

    /** Starts an app you've already configured. */
    public static TestApp start(MarlinApp app) {
        return new TestApp(app);
    }

    public TestClient client() {
        return client;
    }

    public MarlinApp app() {
        return app;
    }

    public <T> T get(Class<T> type) {
        return app.container().get(type);
    }

    @Override
    public void close() {
        running.stop();
    }
}
