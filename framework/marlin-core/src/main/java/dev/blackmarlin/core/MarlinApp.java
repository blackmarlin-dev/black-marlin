package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.HealthCheck;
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
import java.util.Optional;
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

    static final String JDK_IN_PRODUCTION = "marlin.server.jdk-in-production";

    /**
     * The JDK's built-in server is for tests and small tools: in the prod profile, say so and name
     * Helidon, unless the app says it knowingly runs this way (ADR 0044).
     */
    private void warnAboutTheJdkEngineInProduction(Engine engine) {
        if (jdkInProductionWarning(engine.name(), config.hasProfile("prod"), config.getBoolean(JDK_IN_PRODUCTION, false))) {
            LOG.log(System.Logger.Level.WARNING, "This app serves HTTP with the JDK's built-in server in the prod profile."
                + " It's meant for tests and small tools: it reads its limits once per JVM and isn't hardened as Helidon is."
                + " Add dev.blackmarlin:marlin-server-helidon (`marlin new` apps have it), or set " + JDK_IN_PRODUCTION
                + ": true if this app knowingly runs on it.");
        }
    }

    static boolean jdkInProductionWarning(String engine, boolean prod, boolean acknowledged) {
        return "jdk".equals(engine) && prod && !acknowledged;
    }

    private final long createdAt = System.nanoTime();
    private final Config config;
    private final Container container = new Container();
    private final dev.blackmarlin.core.metrics.Metrics metrics;
    private final List<Route> declared = new ArrayList<>();
    private final List<Middleware> middlewares = new ArrayList<>();
    private final List<dev.blackmarlin.core.http.Interceptor> interceptors = new ArrayList<>();
    /** Global interceptors for gRPC calls and events; HTTP's are {@link #interceptors}. */
    private volatile List<dev.blackmarlin.core.http.Interceptor> grpcInterceptors = List.of();
    private volatile List<dev.blackmarlin.core.http.Interceptor> eventInterceptors = List.of();
    private dev.blackmarlin.core.http.IdempotencyStore idempotencyStore;
    private dev.blackmarlin.core.http.RateLimitStore rateLimitStore;
    private dev.blackmarlin.core.audit.Audit audit = dev.blackmarlin.core.audit.Audit.logOnly();
    private dev.blackmarlin.core.spi.Broadcast broadcast;
    private Router router;
    private String host;
    private Integer port;
    private String globalPrefix = "";
    private ErrorHandler errorHandler;
    private final dev.blackmarlin.core.errors.Errors errors = loadErrorRules();
    private String styleName = "none";
    private String basePackage = "";
    private final Map<String, String> startupLinks = new java.util.LinkedHashMap<>();
    private final Map<String, StartupTask> beforeListen = new java.util.LinkedHashMap<>();
    private final Map<String, OneOff.Registered> commands = new java.util.LinkedHashMap<>();
    private final Map<String, java.util.function.Consumer<RunningApp>> afterListen = new java.util.LinkedHashMap<>();
    private final Map<String, Runnable> onShutdown = new java.util.LinkedHashMap<>();
    private final dev.blackmarlin.core.http.EventChannels eventChannels = new dev.blackmarlin.core.http.EventChannels();
    private final dev.blackmarlin.core.http.LiveChanges liveChanges = new dev.blackmarlin.core.http.LiveChanges();
    private volatile State state = State.STARTING;
    private volatile List<dev.blackmarlin.core.access.Authenticator> authenticators = List.of();
    private volatile dev.blackmarlin.core.access.AccessSource accessSource = dev.blackmarlin.core.access.AccessSource.TOKEN;
    private RunningApp running;
    private volatile HttpPipeline pipeline;
    private final List<dev.blackmarlin.core.spi.Protocol> protocols = new ArrayList<>();
    private volatile HealthRoutes healthRoutes;

    /** Where the app is in its life; {@code /health/ready} is up only when READY. */
    enum State {
        STARTING,
        READY,
        STOPPING
    }

    /**
     * A one-off command a module adds, such as {@code seed} from marlin-data. It runs instead of
     * the server; see {@link #command}.
     */
    @FunctionalInterface
    public interface Command {

        /**
         * Runs the command. What it prints goes to the console of whoever ran it.
         *
         * @return the exit code: 0 when it worked
         * @throws Exception to fail with exit code 1 and the exception's message
         */
        int run() throws Exception;
    }

    /**
     * Work that must finish before the server accepts requests, such as database migrations.
     */
    @FunctionalInterface
    public interface StartupTask {

        /**
         * Runs the task.
         *
         * @throws Exception to stop the app from starting
         */
        void run() throws Exception;
    }

    MarlinApp(Config config) {
        this.config = config;
        container.register(Config.class, config);
        container.register(MarlinApp.class, this);
        container.register(Container.class, container);
        this.metrics = new dev.blackmarlin.core.metrics.Metrics(config.getInt("marlin.metrics.max-series", 1000));
        container.register(dev.blackmarlin.core.metrics.Metrics.class, metrics);
        // Server-sent events to subscribed streams on every instance (ADR 0064); a Broadcast subscriber.
        container.register(dev.blackmarlin.core.http.EventChannels.class, eventChannels);
        // Tells clients' caches what changed (ADR 0043), when marlin.client.changes.enabled; a Broadcast subscriber.
        container.register(dev.blackmarlin.core.http.LiveChanges.class, liveChanges);
        // The caller's device and network for business logic (ADR 0059); marlin-devices and marlin-network fill them in.
        dev.blackmarlin.core.client.DeviceContext device = new dev.blackmarlin.core.client.DeviceContext();
        dev.blackmarlin.core.client.NetworkContext network = new dev.blackmarlin.core.client.NetworkContext();
        container.register(dev.blackmarlin.core.client.DeviceContext.class, device);
        container.register(dev.blackmarlin.core.client.NetworkContext.class, network);
        container.register(dev.blackmarlin.core.client.ClientContext.class, new dev.blackmarlin.core.client.ClientContext(device, network));
        // Reloads config while the app runs; a Lifecycle (watches ./config), a HealthCheck and a Broadcast subscriber.
        container.register(dev.blackmarlin.core.config.ConfigReloader.class,
            new dev.blackmarlin.core.config.ConfigReloader(config, container));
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
     * Adds an interceptor for every call of the kinds named, such as
     * {@code app.useInterceptor(timing, HTTP, GRPC, EVENT)}. Without kinds it's for routes only,
     * as {@link #useInterceptor(dev.blackmarlin.core.http.Interceptor)} is. An interceptor that
     * reads {@link dev.blackmarlin.core.http.Invocation#route()} should check
     * {@link dev.blackmarlin.core.http.Invocation#type()} first, or be applied to HTTP only.
     *
     * @param interceptor the interceptor
     * @param types       the kinds of call it runs around
     * @return this app
     */
    public MarlinApp useInterceptor(dev.blackmarlin.core.http.Interceptor interceptor,
                                    dev.blackmarlin.core.http.Invocation.Type... types) {
        java.util.Objects.requireNonNull(interceptor, "interceptor");
        java.util.Set<dev.blackmarlin.core.http.Invocation.Type> kinds = types.length == 0
            ? java.util.EnumSet.of(dev.blackmarlin.core.http.Invocation.Type.HTTP) : java.util.EnumSet.copyOf(List.of(types));
        for (var kind : kinds) {
            switch (kind) {
                case HTTP -> interceptors.add(interceptor);
                case GRPC -> grpcInterceptors = append(grpcInterceptors, interceptor);
                case EVENT -> eventInterceptors = append(eventInterceptors, interceptor);
            }
        }
        return this;
    }

    private static List<dev.blackmarlin.core.http.Interceptor> append(List<dev.blackmarlin.core.http.Interceptor> list,
                                                                     dev.blackmarlin.core.http.Interceptor interceptor) {
        List<dev.blackmarlin.core.http.Interceptor> copy = new ArrayList<>(list);
        copy.add(interceptor);
        return List.copyOf(copy);
    }

    /**
     * The global interceptors for one kind of call, in the order added; for gRPC and events, which
     * marlin-grpc and marlin-kafka run around each call.
     *
     * @param type the kind of call
     * @return the interceptors
     */
    public List<dev.blackmarlin.core.http.Interceptor> interceptors(dev.blackmarlin.core.http.Invocation.Type type) {
        return switch (type) {
            case HTTP -> List.copyOf(interceptors);
            case GRPC -> grpcInterceptors;
            case EVENT -> eventInterceptors;
        };
    }

    /**
     * Messages to every instance: the provided {@link dev.blackmarlin.core.spi.Broadcast}, such
     * as marlin-redis's, or one within this process. Set when the app starts.
     *
     * @return the broadcast, or null before {@link #listen()}
     */
    public dev.blackmarlin.core.spi.Broadcast broadcast() {
        return broadcast;
    }

    /**
     * Sets where {@code @Idempotent} routes keep their responses. Without this, a provided
     * {@code IdempotencyStore} (such as marlin-redis's) is used, or one in this process's memory,
     * which is right for one instance; several instances need a shared store.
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

    /**
     * Sets where {@code @RateLimit} routes count requests. Without this, a provided
     * {@code RateLimitStore} (such as marlin-redis's) is used, or one in this process's memory,
     * which counts per instance; several instances need a shared store.
     *
     * @param store the store
     * @return this app
     */
    public MarlinApp rateLimitStore(dev.blackmarlin.core.http.RateLimitStore store) {
        this.rateLimitStore = store;
        return this;
    }

    /**
     * The store {@code @RateLimit} routes use, created in memory on first use if none was set.
     *
     * @return the store
     */
    public synchronized dev.blackmarlin.core.http.RateLimitStore rateLimitStore() {
        if (rateLimitStore == null) {
            rateLimitStore = new dev.blackmarlin.core.http.InMemoryRateLimitStore();
        }
        return rateLimitStore;
    }

    /**
     * Where this app's audit events go: the audit log and the provided {@code AuditSink}s. Set
     * when the app starts.
     *
     * @return the audit, which only logs before {@link #listen()}
     */
    public dev.blackmarlin.core.audit.Audit audit() {
        return audit;
    }

    /**
     * Runs the health checks now and answers as {@code /health/ready} does: {@code status} (UP or
     * DOWN), and {@code checks} with each check's result.
     *
     * @return the report; {@code STARTING} before the app listens
     */
    public Map<String, Object> health() {
        HealthRoutes routes = healthRoutes;
        return routes == null ? Map.of("status", "STARTING") : routes.report();
    }

    /**
     * The app's counters, gauges and timers (ADR 0029). Features register theirs from
     * {@code install}; providers that implement {@code MetricsSource} are registered at startup.
     *
     * @return the metrics, the same object apps inject
     */
    public dev.blackmarlin.core.metrics.Metrics metrics() {
        return metrics;
    }

    /**
     * Handles what nothing else answers for: an exception that isn't Marlin's own, has no
     * {@code @ErrorStatus} and no {@link dev.blackmarlin.core.errors.ErrorMapper}. It may write a
     * response; if it doesn't, the request answers 500.
     *
     * @param handler the handler
     * @return this app
     */
    public MarlinApp onError(ErrorHandler handler) {
        this.errorHandler = handler;
        return this;
    }

    /**
     * What the app's exceptions mean: the {@code @ErrorStatus} and {@code @NotRetryable} classes on
     * the classpath and the {@link dev.blackmarlin.core.errors.ErrorMapper} providers, which
     * generated wiring registers. Routes and rpcs consult it before their defaults; Kafka
     * consumers and queue workers ask it whether to retry (ADR 0051).
     *
     * @return the error answers
     */
    public dev.blackmarlin.core.errors.Errors errors() {
        return errors;
    }

    private static dev.blackmarlin.core.errors.Errors loadErrorRules() {
        dev.blackmarlin.core.errors.Errors errors = new dev.blackmarlin.core.errors.Errors();
        for (dev.blackmarlin.core.errors.ErrorRules rules : ServiceLoader.load(dev.blackmarlin.core.errors.ErrorRules.class)) {
            rules.register(errors);
        }
        return errors;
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

    /**
     * The access check for a route that isn't {@code @Public}, as the generated wiring adds it:
     * 401 without a signed-in caller, 403 without the roles or permissions the rule names.
     */
    public Middleware access(dev.blackmarlin.core.access.AccessRule rule) {
        return new dev.blackmarlin.core.access.AccessCheck(rule, () -> authenticators, () -> accessSource);
    }

    /**
     * Decides which roles and permissions signed-in callers hold: the one AccessSource provider,
     * or the authenticator's own claims ({@code AccessSource.TOKEN}). Set when the app starts.
     */
    public dev.blackmarlin.core.access.AccessSource accessSource() {
        return accessSource;
    }

    /** The authenticators routes ask, in registration order; filled in when the app starts. */
    public List<dev.blackmarlin.core.access.Authenticator> authenticators() {
        return authenticators;
    }

    /** Registers a framework route (Dev UI, OpenAPI, health) that the global prefix doesn't apply to. */
    public MarlinApp internalRoute(HttpMethod method, String path, Handler handler, String source) {
        assertNotStarted();
        declared.add(new Route(method, path, List.of(), handler, source, true));
        return this;
    }

    /**
     * Adds code that sees each request once its response is ready, with the SQL it ran, such as
     * the Dev UI's query timeline. It runs on the request's thread: keep it quick.
     *
     * @param observer called once per request
     * @return this app
     */
    public synchronized MarlinApp onRequestCompleted(java.util.function.Consumer<dev.blackmarlin.core.http.CompletedRequest> observer) {
        requestObservers.add(observer);
        return this;
    }

    private final List<java.util.function.Consumer<dev.blackmarlin.core.http.CompletedRequest>> requestObservers =
        new java.util.ArrayList<>();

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

    /**
     * Runs {@code task} after every feature is installed and before the server listens, so no
     * request arrives before it's done. Tasks run in the order added. One that throws stops the
     * app from starting: a runtime exception is rethrown as it is, so its message should name the fix.
     *
     * @param name a short name for errors, such as {@code migrations}
     * @param task the work
     * @return this app
     */
    public MarlinApp beforeListen(String name, StartupTask task) {
        assertNotStarted();
        beforeListen.put(name, task);
        return this;
    }

    /**
     * Adds a one-off command. Started with {@code --marlin.run=<name>} (which {@code marlin seed}
     * and the like pass), the app installs its features and runs its startup tasks, such as
     * migrations, then runs the command instead of listening, and exits with its code. Features
     * call this from {@code install}.
     *
     * @param name        what {@code --marlin.run} names, such as {@code seed}
     * @param description one line for the list an unknown name prints
     * @param command     the work
     * @return this app
     */
    public MarlinApp command(String name, String description, Command command) {
        assertNotStarted();
        OneOff.Registered before = commands.putIfAbsent(name, new OneOff.Registered(description, command));
        if (before != null) {
            throw new IllegalStateException("Two modules add a command named '" + name + "'. Keep one of them.");
        }
        return this;
    }

    /**
     * Serves {@code protocol} beside HTTP, such as gRPC (ADR 0037). Features call this from
     * {@code install}; the engine refuses to start if it can't serve it.
     *
     * @param protocol what the engine is handed
     * @return this app
     */
    public MarlinApp protocol(dev.blackmarlin.core.spi.Protocol protocol) {
        assertNotStarted();
        protocols.add(protocol);
        return this;
    }

    /**
     * Runs {@code work} as a request over {@code exchange}, for protocols served beside HTTP: the
     * access check, {@link dev.blackmarlin.core.http.Context#current()}, audit and metrics work as
     * for a route. Only once the app has started.
     *
     * @param exchange the call, seen as a request: its method, path and headers
     * @param work     what to run
     * @return what {@code work} returns
     * @throws Exception what {@code work} throws
     */
    public <T> T call(dev.blackmarlin.core.spi.Exchange exchange, java.util.concurrent.Callable<T> work) throws Exception {
        HttpPipeline p = pipeline;
        if (p == null) {
            throw new IllegalStateException("The app hasn't started yet, so it can't take calls. Call it after start().");
        }
        return p.call(exchange, work);
    }

    /**
     * Runs {@code task} once the app is ready: the server listens and every {@code onStart} has
     * run. Registries use it to announce the app with the port it got. One that throws stops the
     * app, so its message should name the fix.
     *
     * @param name a short name for errors, such as {@code consul}
     * @param task the work, given the running app
     * @return this app
     */
    public MarlinApp afterListen(String name, java.util.function.Consumer<RunningApp> task) {
        assertNotStarted();
        afterListen.put(name, task);
        return this;
    }

    /**
     * Runs {@code task} as shutdown starts: once {@code /health/ready} answers 503 and before the
     * drain delay, while requests are still served. Registries use it to remove the app so callers
     * stop picking it. A task that throws is logged and the shutdown goes on.
     *
     * @param name a short name for logs, such as {@code consul}
     * @param task the work
     * @return this app
     */
    public MarlinApp onShutdown(String name, Runnable task) {
        assertNotStarted();
        onShutdown.put(name, task);
        return this;
    }

    /**
     * Whether the app has started and isn't shutting down: what {@code /health/ready} reports
     * before it runs the health checks.
     *
     * @return true between the end of startup and the start of shutdown
     */
    public boolean ready() {
        return state == State.READY;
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

    /**
     * Installs features, runs startup tasks, starts the server and every {@code onStart}. With
     * {@code --marlin.config.check=true} it stops after installing features and exits instead,
     * 0 when startup would get this far and 1 when it wouldn't.
     *
     * @return the running app
     */
    public RunningApp listen() {
        return start(null);
    }

    public RunningApp listen(int port) {
        return start(port);
    }

    private synchronized RunningApp start(Integer explicitPort) {
        assertNotStarted();
        if (AotTraining.requested(config) && !ConfigCheck.requested(config)) {
            try {
                return start(explicitPort, true);
            } catch (RuntimeException | Error e) {
                AotTraining.stopped(e);
                throw e;
            }
        }
        return start(explicitPort, false);
    }

    /** With {@code training}, the AOT training run: no startup tasks or onStart, a free local port. */
    private RunningApp start(Integer explicitPort, boolean training) {

        if (ConfigCheck.requested(config)) {
            try {
                for (Feature feature : ServiceLoader.load(Feature.class)) {
                    feature.install(this);
                }
            } catch (RuntimeException | Error e) {
                ConfigCheck.failed(e);
                throw e;
            }
            ConfigCheck.passed(config, container);
            return null;
        }
        dev.blackmarlin.core.json.Json.bigDecimalsAsStrings(config.getBoolean("marlin.json.big-decimal-as-string", false));
        for (Feature feature : ServiceLoader.load(Feature.class)) {
            if (training) {
                AotTraining.install(feature, this);
            } else {
                feature.install(this);
            }
        }
        boolean devOrTest = config.hasProfile("dev") || config.hasProfile("test");
        healthRoutes = new HealthRoutes(() -> state, this::healthChecks, config.getDuration("marlin.health.timeout", Duration.ofSeconds(5)),
            config.getBoolean("marlin.health.details", devOrTest));
        healthRoutes.register(this);
        ClientContract.register(this, config, classLoader());
        if (liveChanges.start(config.getBoolean(dev.blackmarlin.core.http.LiveChanges.ENABLED, false), classLoader(), this::routes,
            () -> authenticators, () -> accessSource, () -> dev.blackmarlin.core.spi.DataScope.combine(distinct(dev.blackmarlin.core.spi.DataScope.class)))) {
            // Under the global prefix, where the TypeScript client's baseUrl points.
            internalRoute(HttpMethod.GET, Route.normalize(globalPrefix, dev.blackmarlin.core.http.LiveChanges.PATH), liveChanges::serve,
                "marlin-core#live-changes");
        }
        for (Map.Entry<String, StartupTask> task : training ? Map.<String, StartupTask>of().entrySet() : beforeListen.entrySet()) {
            try {
                task.getValue().run();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("Startup task '" + task.getKey() + "' failed: " + e.getMessage(), e);
            }
        }
        java.util.Optional<String> oneOff = training ? java.util.Optional.empty() : OneOff.requested(config);
        if (oneOff.isPresent()) {
            OneOff.run(oneOff.get(), commands);
            return null;
        }

        authenticators = distinct(dev.blackmarlin.core.access.Authenticator.class);
        if (authenticators.isEmpty()) {
            declared.stream()
                .flatMap(r -> r.middlewares().stream()
                    .filter(dev.blackmarlin.core.access.AccessCheck.class::isInstance)
                    .map(m -> java.util.Map.entry(r, (dev.blackmarlin.core.access.AccessCheck) m)))
                .findFirst()
                .ifPresent(e -> {
                    throw new IllegalStateException(e.getKey().source() + " needs a signed-in caller, but no Authenticator is"
                        + " provided, so every call would get 401. Provide one, for example JwtAuthenticator from marlin-security"
                        + " (`marlin add security`), or " + e.getValue().howToOpen() + ".");
                });
        }
        List<dev.blackmarlin.core.access.AccessSource> sources = distinct(dev.blackmarlin.core.access.AccessSource.class);
        if (sources.size() > 1) {
            throw new IllegalStateException("Only one AccessSource may decide who holds which roles, but "
                + sources.stream().map(x -> x.getClass().getSimpleName()).toList() + " are provided. Keep one provider.");
        }
        accessSource = sources.isEmpty() ? dev.blackmarlin.core.access.AccessSource.TOKEN : sources.getFirst();
        if (!accessSource.storesGroups()) {
            for (Route r : declared) {
                for (Middleware m : r.middlewares()) {
                    if (m instanceof dev.blackmarlin.core.access.AccessCheck check && !check.rule().storedGroups().isEmpty()) {
                        String group = check.rule().storedGroups().getFirst().name();
                        throw new IllegalStateException(r.source() + " requires group " + group + ", whose members are stored,"
                            + " but " + (sources.isEmpty() ? "no AccessSource is provided" : accessSource.getClass().getSimpleName()
                            + " doesn't store groups") + ". Add one with `marlin add access` (roles and groups in the database),"
                            + " or list " + group + "'s members in code.");
                    }
                }
            }
        }

        List<dev.blackmarlin.core.spi.Broadcast> broadcasts = distinct(dev.blackmarlin.core.spi.Broadcast.class);
        if (broadcasts.size() > 1) {
            throw new IllegalStateException("Only one Broadcast may carry messages between instances, but "
                + broadcasts.stream().map(x -> x.getClass().getSimpleName()).toList() + " are provided. Keep one provider.");
        }
        broadcast = broadcasts.isEmpty() ? dev.blackmarlin.core.spi.Broadcast.local() : broadcasts.getFirst();
        for (dev.blackmarlin.core.spi.Broadcast.Subscriber subscriber : distinct(dev.blackmarlin.core.spi.Broadcast.Subscriber.class)) {
            subscriber.connect(broadcast);
        }
        if (idempotencyStore == null) {
            List<dev.blackmarlin.core.http.IdempotencyStore> stores = distinct(dev.blackmarlin.core.http.IdempotencyStore.class);
            if (stores.size() > 1) {
                throw new IllegalStateException("@Idempotent routes can use one IdempotencyStore, but "
                    + stores.stream().map(x -> x.getClass().getSimpleName()).toList() + " are provided. Keep one provider.");
            }
            if (!stores.isEmpty()) {
                idempotencyStore = stores.getFirst();
            }
        }

        if (rateLimitStore == null) {
            List<dev.blackmarlin.core.http.RateLimitStore> stores = distinct(dev.blackmarlin.core.http.RateLimitStore.class);
            if (stores.size() > 1) {
                throw new IllegalStateException("@RateLimit routes can use one RateLimitStore, but "
                    + stores.stream().map(x -> x.getClass().getSimpleName()).toList() + " are provided. Keep one provider.");
            }
            if (!stores.isEmpty()) {
                rateLimitStore = stores.getFirst();
            }
        }

        List<dev.blackmarlin.core.spi.ViewRenderer> renderers = distinct(dev.blackmarlin.core.spi.ViewRenderer.class);
        if (renderers.size() > 1) {
            throw new IllegalStateException("Views can be rendered by one template engine, but "
                + renderers.stream().map(x -> x.getClass().getSimpleName()).toList() + " are provided. Keep one provider.");
        }

        Router built = new Router();
        declared.stream().map(this::effective).forEach(built::add);
        this.router = built;

        Engine engine = engine(config.getString("marlin.server.engine", ""));
        warnAboutTheJdkEngineInProduction(engine);

        String bindHost = training ? "127.0.0.1" : host != null ? host : config.getString("marlin.server.host", "0.0.0.0");
        int bindPort = training ? 0 : explicitPort != null ? explicitPort : port != null ? port : config.getInt("marlin.server.port", Marlin.DEFAULT_PORT);
        Duration grace = config.getDuration("marlin.server.shutdown-grace", Duration.ofSeconds(10));
        Duration drainDelay = config.getDuration("marlin.server.drain-delay", Duration.ZERO);
        dev.blackmarlin.core.spi.ServerLimits limits = dev.blackmarlin.core.spi.ServerLimits.from(config);
        boolean exposeErrors = devOrTest;

        HttpPipeline pipeline = new HttpPipeline(built, withDefaults(middlewares), interceptors, errorHandler, config, exposeErrors);
        audit = new dev.blackmarlin.core.audit.Audit(distinct(dev.blackmarlin.core.audit.AuditSink.class),
            config.getBoolean("marlin.audit.log", true), java.time.Clock.systemUTC()).install();
        pipeline.audit(audit);
        pipeline.errors(errors);
        pipeline.views(renderers.isEmpty() ? null : renderers.getFirst(), distinct(dev.blackmarlin.core.spi.ViewGlobals.class));
        pipeline.eventChannels(eventChannels);
        pipeline.liveChanges(liveChanges);
        requestObservers.forEach(pipeline::observe);
        registerMetrics(pipeline);
        this.pipeline = pipeline;
        RunningServer server;
        // In dev, a port of Marlin's range that another program holds moves to the next free one in
        // the range. Elsewhere the port never moves: load balancers and probes expect it.
        boolean mayMove = config.hasProfile("dev") && bindPort >= Marlin.DEFAULT_PORT && bindPort < Marlin.LAST_PORT;
        int tried = bindPort;
        while (true) {
            try {
                server = engine.start(new ServerOptions(bindHost, tried, grace, protocols, limits), pipeline);
                break;
            } catch (java.net.BindException e) {
                if (mayMove && tried < Marlin.LAST_PORT) {
                    tried++;
                    continue;
                }
                throw new UncheckedIOException("Cannot listen on " + bindHost + ":" + tried + (tried != bindPort
                    ? ": every port from " + bindPort + " to " + Marlin.LAST_PORT + " is taken" : ": another process is using it")
                    + ". Stop that process, or change marlin.server.port (MARLIN_SERVER_PORT).", e);
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot listen on " + bindHost + ":" + tried + ": " + e.getMessage()
                    + ". Change marlin.server.host or marlin.server.port (MARLIN_SERVER_PORT).", e);
            }
        }
        if (tried != bindPort) {
            LOG.log(System.Logger.Level.WARNING, "Port " + bindPort + " is taken, so this dev app listens on " + tried
                + ". Set marlin.server.port to choose one.");
        }
        if (training) {
            try {
                AotTraining.exercise(server.port());
            } finally {
                server.stop(Duration.ZERO);
            }
            AotTraining.done();
            return null;
        }

        List<Lifecycle> lifecycles = distinct(Lifecycle.class);
        RunningApp app = new RunningApp(server, engine.name(), bindHost, grace, drainDelay, this::shuttingDown,
            pipeline::inFlight, () -> stopAll(lifecycles));
        this.running = app;
        for (Lifecycle l : lifecycles) {
            try {
                l.onStart();
            } catch (Exception e) {
                app.stop();
                throw new IllegalStateException("Startup failed in " + l.getClass().getName() + ".onStart(): " + e.getMessage(), e);
            }
        }
        state = State.READY;
        for (Map.Entry<String, java.util.function.Consumer<RunningApp>> task : afterListen.entrySet()) {
            try {
                task.getValue().accept(app);
            } catch (RuntimeException e) {
                app.stop();
                throw e;
            }
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("marlin-shutdown").unstarted(app::stop));

        if (LOG.isLoggable(System.Logger.Level.INFO)) {
            LOG.log(System.Logger.Level.INFO, (Object) banner(app, engine.name(), uptime().toMillis()));
        }
        return app;
    }

    /**
     * The engine named by {@code marlin.server.engine}, or the highest-priority one on the
     * classpath, so an app with both engines gets Helidon unless it asks for the JDK server.
     */
    private static Engine engine(String wanted) {
        return engine(wanted, ServiceLoader.load(Engine.class).stream().map(ServiceLoader.Provider::get).toList());
    }

    /** Black Marlin's own engines, so a name outside them isn't told to add a module that doesn't exist. */
    private static final List<String> MARLIN_ENGINES = List.of("helidon", "jdk");

    static Engine engine(String wanted, List<Engine> engines) {
        if (engines.isEmpty()) {
            throw new IllegalStateException("No HTTP engine found. Add dev.blackmarlin:marlin-server-helidon"
                + " (production) or dev.blackmarlin:marlin-server-jdk (no dependencies) to your dependencies.");
        }
        if (wanted.isBlank()) {
            return engines.stream().max(java.util.Comparator.comparingInt(Engine::priority)).orElseThrow();
        }
        String name = wanted.strip();
        String available = engines.stream().map(Engine::name).sorted().collect(java.util.stream.Collectors.joining(", "));
        return engines.stream().filter(e -> e.name().equals(name)).findFirst().orElseThrow(() -> new IllegalStateException(
            MARLIN_ENGINES.contains(name)
                ? "marlin.server.engine is '" + name + "', but that engine isn't on the classpath. Available: " + available
                    + ". Add dev.blackmarlin:marlin-server-" + name + " or change the setting."
                : "marlin.server.engine is '" + name + "', which isn't an HTTP engine. Black Marlin's engines are helidon"
                    + " and jdk; on the classpath: " + available + ". Set it to one of those, or remove it to use "
                    + engines.stream().max(java.util.Comparator.comparingInt(Engine::priority)).orElseThrow().name() + "."));
    }

    /**
     * The global middleware with CORS from {@code marlin.cors.*} and the security headers added
     * first, after the request logger, so preflight requests are answered before anything can
     * refuse them and every response, errors too, carries the headers. The {@code Marlin-Api}
     * header with the API's fingerprint goes first of all.
     */
    private List<Middleware> withDefaults(List<Middleware> global) {
        List<Middleware> out = new ArrayList<>(global);
        int at = out.indexOf(dev.blackmarlin.core.http.Middlewares.REQUEST_LOGGER) + 1;
        Optional<dev.blackmarlin.core.http.Cors> cors = dev.blackmarlin.core.http.Cors.fromConfig(config);
        if (cors.isPresent()) {
            if (global.stream().anyMatch(dev.blackmarlin.core.http.Cors.class::isInstance)) {
                throw new IllegalStateException("CORS is set up twice: marlin.cors.origins is set and the app also uses a Cors"
                    + " middleware. Keep one: remove the use(Cors...) call or the marlin.cors settings.");
            }
            out.add(at++, cors.get());
        } else {
            int own = indexOf(out, dev.blackmarlin.core.http.Cors.class);
            if (own >= at) {
                at = own + 1;
            }
        }
        if (indexOf(out, dev.blackmarlin.core.http.SecurityHeaders.class) < 0) {
            Optional<dev.blackmarlin.core.http.SecurityHeaders> headers = dev.blackmarlin.core.http.SecurityHeaders.fromConfig(config);
            if (headers.isPresent()) {
                out.add(at, headers.get());
            }
        }
        int first = out.indexOf(dev.blackmarlin.core.http.Middlewares.REQUEST_LOGGER) + 1;
        ClientContract.fingerprint(classLoader()).ifPresent(f -> out.add(first, ClientContract.header(f)));
        return out;
    }

    private static ClassLoader classLoader() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null ? context : MarlinApp.class.getClassLoader();
    }

    private static int indexOf(List<Middleware> list, Class<?> type) {
        for (int i = 0; i < list.size(); i++) {
            if (type.isInstance(list.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Providers that implement HealthCheck, found once the container is complete. The config
     * check joins once a reload has changed something, so an app that never reloads keeps a bare
     * readiness answer.
     */
    private List<HealthCheck> healthChecks() {
        return distinct(HealthCheck.class).stream()
            .filter(c -> !(c instanceof dev.blackmarlin.core.config.ConfigReloader r) || r.version() > 1)
            .toList();
    }

    /** The JVM's and the server's metrics, and those of every provider that has its own. */
    private void registerMetrics(HttpPipeline pipeline) {
        dev.blackmarlin.core.metrics.JvmMetrics.register(metrics);
        pipeline.metrics(metrics);
        metrics.gauge("http.server.event_streams", "Server-sent event streams open now", "", eventChannels::open);
        metrics.gauge("http.server.active_requests", "Requests being handled now", "", pipeline::inFlight);
        pipeline.observe(this::recordRequest);
        for (dev.blackmarlin.core.metrics.MetricsSource source : distinct(dev.blackmarlin.core.metrics.MetricsSource.class)) {
            source.registerMetrics(metrics);
        }
    }

    private static final String[] METHODS = {"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "other"};
    private static final String[] STATUS_CLASSES = {"1xx", "2xx", "3xx", "4xx", "5xx", "other"};
    /** Each route's request timers by method and status class, found once rather than on every request. */
    private final java.util.concurrent.ConcurrentHashMap<String, dev.blackmarlin.core.metrics.Timer[]> requestTimers =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** Times the app's own requests; health probes, the Dev UI and metric scrapes aren't counted. */
    private void recordRequest(dev.blackmarlin.core.http.CompletedRequest request) {
        if (request.internal()) {
            return;
        }
        String route = request.route() == null ? "unmatched" : request.route();
        int status = request.status();
        int slot = methodIndex(request.method()) * STATUS_CLASSES.length
            + (status >= 100 && status < 600 ? status / 100 - 1 : STATUS_CLASSES.length - 1);
        dev.blackmarlin.core.metrics.Timer[] timers = requestTimers.get(route);
        if (timers == null) {
            timers = requestTimers.computeIfAbsent(route, r -> new dev.blackmarlin.core.metrics.Timer[METHODS.length * STATUS_CLASSES.length]);
        }
        dev.blackmarlin.core.metrics.Timer timer = timers[slot];
        if (timer == null) {
            // Metrics returns the same timer for the same tags, so a race here only repeats the lookup.
            timer = metrics.timer("http.server.requests", "Requests handled, by route and status class",
                "method", METHODS[slot / STATUS_CLASSES.length], "route", route, "status", STATUS_CLASSES[slot % STATUS_CLASSES.length]);
            timers[slot] = timer;
        }
        timer.recordNanos(request.time().toNanos());
    }

    private static int methodIndex(String method) {
        return switch (method) {
            case "GET" -> 0;
            case "HEAD" -> 1;
            case "POST" -> 2;
            case "PUT" -> 3;
            case "PATCH" -> 4;
            case "DELETE" -> 5;
            case "OPTIONS" -> 6;
            default -> 7;
        };
    }

    /** Providers of a type, each once even when registered under several types. */
    private <T> List<T> distinct(Class<T> type) {
        java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        return container.all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }

    private Route effective(Route r) {
        if (r.internal() || globalPrefix.isEmpty()) {
            return r;
        }
        return new Route(r.method(), Route.normalize(globalPrefix, r.path()), r.middlewares(), r.interceptors(), r.handler(),
            r.source(), false);
    }

    private void shuttingDown() {
        state = State.STOPPING;
        // Clients reconnect to an instance that isn't stopping; open streams would hold up the drain.
        eventChannels.closeAll();
        for (Map.Entry<String, Runnable> task : onShutdown.entrySet()) {
            try {
                task.getValue().run();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Shutdown task '" + task.getKey() + "' failed", e);
            }
        }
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
