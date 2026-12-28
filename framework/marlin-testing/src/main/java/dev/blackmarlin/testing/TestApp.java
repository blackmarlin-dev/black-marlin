package dev.blackmarlin.testing;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.RunningApp;
import dev.blackmarlin.core.config.Config;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.function.Consumer;
import java.util.stream.Collectors;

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
 * <p>To replace a provider or set config for one test, use the builder:
 *
 * <pre>{@code
 * try (var app = TestApp.builder(AppModule.class)
 *         .override(PaymentsGateway.class, new FakeGateway())
 *         .property("payments.currency", "EUR")
 *         .start()) {
 *     ...
 * }
 * }</pre>
 *
 * <p>{@link TestResource}s on the test classpath, such as Postgres from
 * {@code marlin-testcontainers}, start first and add their config. For one app per test class
 * with injected parameters, see {@link MarlinTest}.
 */
public final class TestApp implements AutoCloseable {

    private final RunningApp running;
    private final TestClient client;
    private final MarlinApp app;
    private final TestAuthenticator users;
    /** Created on the first TestApp.grpc call, so apps without gRPC never load its types. */
    private Object grpc;

    private TestApp(MarlinApp app) {
        this.app = app;
        TestAuthenticator users = new TestAuthenticator();
        this.users = users;
        app.container().register(TestAuthenticator.class, users);
        // Loopback only: on 0.0.0.0 the OS may pick a port another local program holds on
        // 127.0.0.1, and the client would reach that program instead of the app.
        this.running = app.host("127.0.0.1").listen(0);
        this.client = new TestClient(running.url(), users);
    }

    /** Starts the root module with the {@code test} profile plus any extra profiles. */
    public static TestApp start(Class<?> rootModule, String... extraProfiles) {
        return builder(rootModule).profiles(extraProfiles).start();
    }

    /** Starts an app you've already configured. */
    public static TestApp start(MarlinApp app) {
        return new TestApp(app);
    }

    /**
     * A builder for an app with overridden providers, extra profiles or config.
     *
     * @param rootModule the module to start: usually {@code AppModule}; a feature module starts
     *                   only that module and what it imports
     * @return the builder
     */
    public static Builder builder(Class<?> rootModule) {
        return new Builder(rootModule);
    }

    /** The app's base URL, such as {@code http://127.0.0.1:52114}, for a client of your own. */
    public String url() {
        return running.url();
    }

    public TestClient client() {
        return client;
    }

    public MarlinApp app() {
        return app;
    }

    /**
     * A gRPC stub connected to the app's port (ADR 0037), not signed in:
     * {@code app.grpc(GreeterGrpc::newBlockingStub)}. Needs marlin-grpc.
     *
     * @param stubs makes the stub from a channel, such as {@code GreeterGrpc::newBlockingStub}
     * @return the stub
     */
    public <S> S grpc(java.util.function.Function<io.grpc.Channel, S> stubs) {
        return stubs.apply(grpc().channel(null, null));
    }

    /**
     * A gRPC stub whose calls come from {@code user}, signed in without a real token, as
     * {@code client().as(user)} does for HTTP.
     */
    public <S> S grpcAs(TestUser user, java.util.function.Function<io.grpc.Channel, S> stubs) {
        return stubs.apply(grpc().channel(TestAuthenticator.HEADER, users.header(user)));
    }

    private synchronized TestGrpc grpc() {
        if (grpc == null) {
            grpc = new TestGrpc(running.port());
        }
        return (TestGrpc) grpc;
    }

    /**
     * The provider registered for {@code type}: the class listed in providers, or an interface
     * when exactly one provider implements it.
     */
    public <T> T get(Class<T> type) {
        return find(app, type).orElseThrow(() -> new IllegalStateException("No provider for " + type.getName()
            + " in this app. Start a module that provides it, or import one that exports it."));
    }

    static <T> java.util.Optional<T> find(MarlinApp app, Class<T> type) {
        var exact = app.container().find(type);
        if (exact.isPresent()) {
            return exact;
        }
        List<Object> matches = app.container().all().values().stream().filter(type::isInstance).distinct().toList();
        if (matches.size() > 1) {
            throw new IllegalStateException(type.getName() + " is ambiguous: " + matches.stream()
                .map(m -> m.getClass().getSimpleName()).collect(Collectors.joining(" and "))
                + " both implement it. Ask for the class you want.");
        }
        return matches.stream().findFirst().map(type::cast);
    }

    @Override
    public void close() {
        if (grpc != null) {
            ((TestGrpc) grpc).close();
        }
        running.stop();
    }

    /** Collects overrides, profiles and config, then starts the app. */
    public static final class Builder {

        private final Class<?> root;
        private final List<String> profiles = new ArrayList<>();
        private final Map<String, String> properties = new LinkedHashMap<>();
        private final Map<Class<?>, Object> overrides = new LinkedHashMap<>();
        private final List<Consumer<MarlinApp>> setup = new ArrayList<>();

        private Builder(Class<?> root) {
            this.root = root;
        }

        /** Profiles to add after {@code test}, such as {@code local}. */
        public Builder profiles(String... names) {
            profiles.addAll(List.of(names));
            return this;
        }

        /**
         * A config value for this app only, with the highest precedence. The key needs a dot,
         * like every app setting: {@code payments.url}.
         */
        public Builder property(String key, String value) {
            if (!key.contains(".")) {
                throw new IllegalArgumentException("Config key '" + key + "' needs a dot, like payments." + key
                    + ": app settings are grouped by prefix.");
            }
            properties.put(key, value);
            return this;
        }

        /**
         * Uses {@code instance} wherever {@code type} is provided or injected; the real provider
         * isn't created. {@code type} is the class listed in a module's providers, or an
         * interface a provider is injected as.
         */
        public <T> Builder override(Class<T> type, T instance) {
            overrides.put(type, instance);
            return this;
        }

        /**
         * Runs {@code configure} on the app before it listens, for what {@code Main} adds after
         * {@code Marlin.create(...)}: middleware, interceptors for every route, a global prefix.
         * Tests start from a module, so {@code Main} doesn't run:
         *
         * <pre>{@code
         * TestApp.builder(AppModule.class).configure(app -> app.use(new RequestIdMiddleware())).start()
         * }</pre>
         */
        public Builder configure(Consumer<MarlinApp> configure) {
            setup.add(Objects.requireNonNull(configure, "configure"));
            return this;
        }

        /** Starts test resources, wires the app with the overrides and listens on a free port. */
        public TestApp start() {
            List<String> allProfiles = new ArrayList<>(List.of("test"));
            allProfiles.addAll(profiles);
            Map<String, String> config = new LinkedHashMap<>();
            String[] baseArgs = args(allProfiles, properties);
            Config testConfig = Config.load(baseArgs);
            for (TestResource resource : ServiceLoader.load(TestResource.class)) {
                resource.start(testConfig).forEach((k, v) -> {
                    if (!properties.containsKey(k)) {
                        config.put(k, v);
                    }
                });
            }
            config.putAll(properties);
            MarlinApp app = Marlin.create(root, a -> overrides.forEach((type, instance) -> override(a, type, instance)),
                args(allProfiles, config));
            List<Class<?>> unused = app.container().unusedOverrides();
            if (!unused.isEmpty()) {
                throw new IllegalStateException("Nothing in " + root.getSimpleName() + "'s modules is "
                    + unused.stream().map(Class::getSimpleName).collect(Collectors.joining(" or "))
                    + ", so the override was never used. Override the class listed in a module's providers, or the"
                    + " interface it's injected as.");
            }
            setup.forEach(step -> step.accept(app));
            return new TestApp(app);
        }

        private static <T> void override(MarlinApp app, Class<T> type, Object instance) {
            app.container().override(type, type.cast(instance));
        }

        private static String[] args(List<String> profiles, Map<String, String> config) {
            List<String> args = new ArrayList<>();
            args.add("--profile=" + String.join(",", profiles));
            config.forEach((k, v) -> args.add("--" + k + "=" + v));
            return args.toArray(String[]::new);
        }
    }
}
