package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.ErrorHandler;
import dev.blackmarlin.core.http.Handler;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpPipeline;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.http.Route;
import dev.blackmarlin.core.http.Router;
import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.core.log.StartupBanner;
import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * The fluent app builder that every style ends in. Create one with
 * {@link Marlin#create(Class, String...)}, configure it, then call {@link #listen()}.
 *
 * <pre>{@code
 * Marlin.create(AppModule.class, args)
 *     .globalPrefix("/api")
 *     .use(Middlewares.requestLogger())
 *     .listen();
 * }</pre>
 */
public final class MarlinApp {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin");

    private final long createdAt = System.nanoTime();
    private final Config config;
    private final Container container = new Container();
    private final List<Route> declared = new ArrayList<>();
    private final List<Middleware> middlewares = new ArrayList<>();
    private final List<dev.blackmarlin.core.http.Interceptor> interceptors = new ArrayList<>();
    private dev.blackmarlin.core.http.IdempotencyStore idempotencyStore;
    private Router router;
    private String host;
    private Integer port;
    private String globalPrefix = "";
    private ErrorHandler errorHandler;
    private String styleName = "none";
    private String basePackage = "";
    private final Map<String, String> startupLinks = new java.util.LinkedHashMap<>();
    private RunningApp running;

    MarlinApp(Config config) {
        this.config = config;
        container.register(Config.class, config);
        container.register(MarlinApp.class, this);
        container.register(Container.class, container);
    }

    // ---------------------------------------------------------------- configuration

    public MarlinApp host(String host) {
        this.host = host;
        return this;
    }

    public MarlinApp port(int port) {
        this.port = port;
        return this;
    }

    /** Prefix for every application route, for example {@code /api}. Framework routes keep their paths. */
    public MarlinApp globalPrefix(String prefix) {
        this.globalPrefix = Route.normalize(prefix).equals("/") ? "" : Route.normalize(prefix);
        return this;
    }

    /** Adds global middleware. It runs for every request, in the order added. */
    public MarlinApp use(Middleware middleware) {
        middlewares.add(middleware);
        return this;
    }

    /** Adds middleware that runs only for paths under a prefix. */
    public MarlinApp use(String pathPrefix, Middleware middleware) {
        String prefix = Route.normalize(pathPrefix);
        return use((ctx, next) -> {
            if (ctx.path().equals(prefix) || ctx.path().startsWith(prefix + "/") || prefix.equals("/")) {
                middleware.handle(ctx, next);
            } else {
                next.run();
            }
        });
    }

    /**
     * Adds an interceptor for every application route, like NestJS's
     * {@code useGlobalInterceptors}. Global interceptors run before a route's own, in the order
     * added. Framework routes (health, docs, Dev UI) skip them.
     *
     * @param interceptor the interceptor
     * @return this app
     */
    public MarlinApp useInterceptor(dev.blackmarlin.core.http.Interceptor interceptor) {
        interceptors.add(interceptor);
        return this;
    }

    /**
     * Sets where {@code @Idempotent} routes keep their responses. The default keeps them in this
     * process's memory, which is right for one instance; several instances need a shared store.
     *
     * @param store the store
     * @return this app
     */
    public MarlinApp idempotencyStore(dev.blackmarlin.core.http.IdempotencyStore store) {
        this.idempotencyStore = store;
        return this;
    }

    /**
     * The store {@code @Idempotent} routes use, created in memory on first use if none was set.
     *
     * @return the store
     */
    public synchronized dev.blackmarlin.core.http.IdempotencyStore idempotencyStore() {
        if (idempotencyStore == null) {
            idempotencyStore = new dev.blackmarlin.core.http.InMemoryIdempotencyStore();
        }
        return idempotencyStore;
    }

    public MarlinApp onError(ErrorHandler handler) {
        this.errorHandler = handler;
        return this;
    }

    /**
     * Registers a route. Styles call this: the NestJS style from generated wiring, the Express
     * style from {@code app.get(...)}-like calls. The global prefix is applied at {@link #listen()}.
     */
    public MarlinApp route(HttpMethod method, String path, List<Middleware> routeMiddleware, Handler handler, String source) {
        return route(method, path, routeMiddleware, List.of(), handler, source);
    }

    /** Registers a route with interceptors of its own, as the NestJS style's generated wiring does. */
    public MarlinApp route(HttpMethod method, String path, List<Middleware> routeMiddleware,
                           List<dev.blackmarlin.core.http.Interceptor> routeInterceptors, Handler handler, String source) {
        assertNotStarted();
        declared.add(new Route(method, path, routeMiddleware, routeInterceptors, handler, source, false));
        return this;
    }

    /** Registers a framework route (Dev UI, OpenAPI, health) that the global prefix doesn't apply to. */
    public MarlinApp internalRoute(HttpMethod method, String path, Handler handler, String source) {
        assertNotStarted();
        declared.add(new Route(method, path, List.of(), handler, source, true));
        return this;
    }

    /**
     * Adds a link to the startup banner, for example {@code docs -> /docs}. Features call this
     * for the pages they serve. The path is relative to the server, without the global prefix.
     *
     * @param label a short lower-case label
     * @param path  the path the link points to
     * @return this app
     */
    public MarlinApp startupLink(String label, String path) {
        startupLinks.put(label, path);
        return this;
    }

    void styleName(String name) {
        this.styleName = name;
    }

    void basePackage(String name) {
        this.basePackage = name;
    }

    // ---------------------------------------------------------------- access

    public Config config() {
        return config;
    }

    public Container container() {
        return container;
    }

    public String globalPrefix() {
        return globalPrefix;
    }

    /**
     * The package of the root module, such as {@code com.example.shop}, or an empty string for an
     * app without one. Logging uses it to tell your stack frames from library frames.
     *
     * @return the base package, or {@code ""}
     */
    public String basePackage() {
        return basePackage;
    }

    /** Effective routes with the global prefix applied. Complete after {@link #listen()}. */
    public List<Route> routes() {
        if (router != null) {
            return router.routes();
        }
        return Collections.unmodifiableList(declared.stream().map(this::effective).toList());
    }

    public Duration uptime() {
        return Duration.ofNanos(System.nanoTime() - createdAt);
    }

    // ---------------------------------------------------------------- start

    public RunningApp listen() {
        return start(null);
    }

    public RunningApp listen(int port) {
        return start(port);
    }

    private synchronized RunningApp start(Integer explicitPort) {
        assertNotStarted();

        for (Feature feature : ServiceLoader.load(Feature.class)) {
            feature.install(this);
        }
        internalRoute(HttpMethod.GET, "/health", ctx -> ctx.json(Map.of("status", "UP")), "marlin-core#health");

        Router built = new Router();
        declared.stream().map(this::effective).forEach(built::add);
        this.router = built;

        Engine engine = ServiceLoader.load(Engine.class).findFirst().orElseThrow(() -> new IllegalStateException(
            "No HTTP engine found. Add dev.blackmarlin:marlin-server-jdk to your dependencies."));

        String bindHost = host != null ? host : config.getString("marlin.server.host", "0.0.0.0");
        int bindPort = explicitPort != null ? explicitPort : port != null ? port : config.getInt("marlin.server.port", 8080);
        Duration grace = config.getDuration("marlin.server.shutdown-grace", Duration.ofSeconds(10));
        boolean exposeErrors = config.hasProfile("dev") || config.hasProfile("test");

        HttpPipeline pipeline = new HttpPipeline(built, middlewares, interceptors, errorHandler, config, exposeErrors);
        RunningServer server;
        try {
            server = engine.start(new ServerOptions(bindHost, bindPort), pipeline);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot listen on " + bindHost + ":" + bindPort
                + ". Is another process using the port? Change marlin.server.port or set MARLIN_SERVER_PORT.", e);
        }

        List<Lifecycle> lifecycles = container.all().values().stream()
            .filter(Lifecycle.class::isInstance).map(Lifecycle.class::cast).toList();
        RunningApp app = new RunningApp(server, bindHost, grace, () -> stopAll(lifecycles));
        this.running = app;
        for (Lifecycle l : lifecycles) {
            try {
                l.onStart();
            } catch (Exception e) {
                app.stop();
                throw new IllegalStateException("Startup failed in " + l.getClass().getName() + ".onStart(): " + e.getMessage(), e);
            }
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("marlin-shutdown").unstarted(app::stop));

        if (LOG.isLoggable(System.Logger.Level.INFO)) {
            LOG.log(System.Logger.Level.INFO, (Object) banner(app, engine.name(), uptime().toMillis()));
        }
        return app;
    }

    private Route effective(Route r) {
        if (r.internal() || globalPrefix.isEmpty()) {
            return r;
        }
        return new Route(r.method(), Route.normalize(globalPrefix, r.path()), r.middlewares(), r.interceptors(), r.handler(),
            r.source(), false);
    }

    private void stopAll(List<Lifecycle> lifecycles) {
        List<Lifecycle> reversed = new ArrayList<>(lifecycles);
        Collections.reverse(reversed);
        for (Lifecycle l : reversed) {
            try {
                l.onStop();
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "onStop failed in " + l.getClass().getName(), e);
            }
        }
    }

    private StartupBanner banner(RunningApp app, String engineName, long ms) {
        List<StartupBanner.Row> rows = new ArrayList<>();
        rows.add(StartupBanner.Row.of("listening", app.url() + globalPrefix));
        startupLinks.forEach((label, path) -> rows.add(StartupBanner.Row.of(label, app.url() + path)));
        String profiles = config.profiles().isEmpty() ? "none" : String.join(", ", config.profiles());
        rows.add(StartupBanner.Row.of("profile", profiles));
        long routes = router.routes().stream().filter(r -> !r.internal()).count();
        rows.add(StartupBanner.Row.of("routes", routes + (routes == 1 ? " route" : " routes"), styleName + " style",
            engineName + " engine on virtual threads"));
        return new StartupBanner(Marlin.VERSION, config.get("app.name").orElse(null), ms, rows);
    }

    private void assertNotStarted() {
        if (running != null) {
            throw new IllegalStateException("The app is already listening; configure it before listen().");
        }
    }
}
