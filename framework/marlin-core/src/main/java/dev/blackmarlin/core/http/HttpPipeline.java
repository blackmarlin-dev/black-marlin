package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.spi.Exchange;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.validation.ValidationException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Runs each request: global middleware, then routing, then route middleware and the handler.
 * Errors become RFC 9457 problem responses. Each request runs with its {@link Context} bound in a
 * {@link ScopedValue}.
 */
public final class HttpPipeline implements RequestDispatcher {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.http");
    private static final System.Logger REQUESTS = System.getLogger("dev.blackmarlin.requests");

    private final Router router;
    private final List<Middleware> global;
    private final List<Interceptor> globalInterceptors;
    private final ErrorHandler errorHandler;
    private final Config config;
    private final boolean exposeErrors;
    private final TrustedProxies proxies;
    private volatile dev.blackmarlin.core.audit.Audit audit = dev.blackmarlin.core.audit.Audit.logOnly();
    private volatile dev.blackmarlin.core.errors.Errors errors;
    private volatile Views views = Views.NONE;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile List<java.util.function.Consumer<CompletedRequest>> observers = List.of();

    public HttpPipeline(Router router, List<Middleware> global, ErrorHandler errorHandler, Config config,
                        boolean exposeErrors) {
        this(router, global, List.of(), errorHandler, config, exposeErrors);
    }

    public HttpPipeline(Router router, List<Middleware> global, List<Interceptor> globalInterceptors,
                        ErrorHandler errorHandler, Config config, boolean exposeErrors) {
        this.router = router;
        this.global = List.copyOf(global);
        this.globalInterceptors = List.copyOf(globalInterceptors);
        this.errorHandler = errorHandler;
        this.config = config;
        this.exposeErrors = exposeErrors;
        this.proxies = TrustedProxies.fromConfig(config);
        this.readWatch = config == null ? ReadWatch.NONE : ReadWatch.from(config);
        this.compression = Compression.from(config);
        this.etags = config == null || config.getBoolean(ETags.ENABLED, true);
        this.tracing = config == null || config.getBoolean(dev.blackmarlin.core.tracing.TraceContext.ENABLED, true);
        this.traceResponse = config != null && config.getBoolean(dev.blackmarlin.core.tracing.TraceContext.RESPONSE_HEADER,
            false);
        this.databaseRetryAfter = String.valueOf(Math.max(1, (config == null ? java.time.Duration.ofSeconds(5)
            : config.getDuration(DATABASE_RETRY_AFTER, java.time.Duration.ofSeconds(5))).toSeconds()));
    }

    /** How long a client is asked to wait when the database is unavailable (ADR 0082). */
    static final String DATABASE_RETRY_AFTER = "marlin.data.retry-after";

    /** The detail a 503 for an unavailable database gives outside dev. */
    public static final String DATABASE_UNAVAILABLE = "The database is unavailable. Try again shortly.";

    private final String databaseRetryAfter;

    private final ReadWatch readWatch;
    private final Compression compression;
    private final boolean tracing;
    private final boolean traceResponse;
    private final boolean etags;

    /**
     * Sets the template engine and view globals that {@link Context#render(View)} uses; MarlinApp
     * sets the app's.
     *
     * @param renderer the template engine, or {@code null} for none
     * @param globals  values every view gets
     * @return this pipeline
     */
    public HttpPipeline views(dev.blackmarlin.core.spi.ViewRenderer renderer, List<dev.blackmarlin.core.spi.ViewGlobals> globals) {
        this.views = new Views(renderer, List.copyOf(globals));
        return this;
    }

    /**
     * Sets what the app's own exceptions answer (ADR 0051), consulted before the defaults.
     *
     * @param errors the app's error answers
     * @return this pipeline
     */
    public HttpPipeline errors(dev.blackmarlin.core.errors.Errors errors) {
        this.errors = errors;
        return this;
    }

    /**
     * Sets the audit that requests record events to; MarlinApp sets the app's.
     *
     * @param audit the app's audit
     * @return this pipeline
     */
    public HttpPipeline audit(dev.blackmarlin.core.audit.Audit audit) {
        this.audit = audit;
        return this;
    }

    private volatile dev.blackmarlin.core.metrics.Metrics metrics;
    private volatile EventChannels eventChannels = new EventChannels();
    private volatile LiveChanges liveChanges;

    /**
     * Sets where succeeded changes are sent to clients' caches (ADR 0043); MarlinApp sets the app's.
     *
     * @param changes the app's live changes
     * @return this pipeline
     */
    public HttpPipeline liveChanges(LiveChanges changes) {
        this.liveChanges = changes;
        return this;
    }

    /**
     * Sets where routes' event streams subscribe (ADR 0064); MarlinApp sets the app's.
     *
     * @param channels the app's channels
     * @return this pipeline
     */
    public HttpPipeline eventChannels(EventChannels channels) {
        this.eventChannels = java.util.Objects.requireNonNull(channels, "channels");
        return this;
    }

    /**
     * Sets the metrics requests can record to, under {@link dev.blackmarlin.core.metrics.Metrics#ATTRIBUTE};
     * MarlinApp sets the app's.
     *
     * @param metrics the app's metrics
     * @return this pipeline
     */
    public HttpPipeline metrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        this.metrics = metrics;
        return this;
    }

    /**
     * Adds code that sees each request once its response is ready, with the SQL it ran. The Dev UI
     * uses it; it runs on the request's thread, so it must be quick and must not throw.
     *
     * @param observer called once per request
     * @return this pipeline
     */
    public synchronized HttpPipeline observe(java.util.function.Consumer<CompletedRequest> observer) {
        List<java.util.function.Consumer<CompletedRequest>> next = new ArrayList<>(observers);
        next.add(observer);
        observers = List.copyOf(next);
        return this;
    }

    /**
     * Requests being handled right now. Graceful shutdown reports it, and warns about any still
     * running when the grace period ends.
     *
     * @return the number of requests in progress
     */
    public int inFlight() {
        return inFlight.get();
    }

    @Override
    public void dispatch(Exchange exchange) {
        inFlight.incrementAndGet();
        try {
            long started = System.nanoTime();
            DefaultContext ctx = new DefaultContext(exchange, config, proxies);
            ctx.tracing = tracing;
            ctx.traceResponse = traceResponse;
            ctx.views = views;
            ctx.readWatch = readWatch;
            ctx.compression = compression;
            ctx.etags = etags;
            ctx.eventChannels = eventChannels;
            ctx.attribute(dev.blackmarlin.core.audit.Audit.ATTRIBUTE, audit);
            if (metrics != null) {
                ctx.attribute(dev.blackmarlin.core.metrics.Metrics.ATTRIBUTE, metrics);
            }
            dev.blackmarlin.core.query.QueryLog queries = dev.blackmarlin.core.query.QueryLog.create();
            ScopedValue.where(RequestScope.CURRENT, ctx).run(() -> dev.blackmarlin.core.query.QueryLog.run(queries, () -> {
                process(ctx);
                // Before the log and the observers, so they see a 304 as one.
                ctx.conditional();
                tellClients(ctx);
                logRequest(ctx);
            }));
            if (!observers.isEmpty()) {
                CompletedRequest done = new CompletedRequest(ctx.rawMethod(), ctx.path(),
                    ctx.route() == null ? null : ctx.route().path(), ctx.route() != null && ctx.route().internal(), ctx.finalStatus(),
                    java.time.Duration.ofNanos(System.nanoTime() - started), queries, java.time.Instant.now(), ctx.requestId());
                for (var observer : observers) {
                    try {
                        observer.accept(done);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "A request observer failed", e);
                    }
                }
            }
            try {
                ctx.commit();
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "Client went away before the response was sent", e);
            } finally {
                ctx.cleanup();
            }
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /**
     * Runs {@code work} as a request over {@code exchange}, for protocols other than HTTP such as
     * gRPC: {@link Context#current()}, the access check, audit, metrics and the query log work as
     * they do for a route, and the call counts as in flight for graceful shutdown. Nothing is sent
     * through the exchange; the caller answers in its own protocol.
     */
    public <T> T call(Exchange exchange, java.util.concurrent.Callable<T> work) throws Exception {
        inFlight.incrementAndGet();
        DefaultContext ctx = new DefaultContext(exchange, config, proxies);
        ctx.tracing = tracing;
        try {
            ctx.views = views;
            ctx.readWatch = readWatch;
            ctx.compression = compression;
            ctx.eventChannels = eventChannels;
            ctx.attribute(dev.blackmarlin.core.audit.Audit.ATTRIBUTE, audit);
            if (metrics != null) {
                ctx.attribute(dev.blackmarlin.core.metrics.Metrics.ATTRIBUTE, metrics);
            }
            dev.blackmarlin.core.query.QueryLog queries = dev.blackmarlin.core.query.QueryLog.create();
            return ScopedValue.where(RequestScope.CURRENT, ctx).call(() -> {
                Object[] result = new Object[1];
                Exception[] failure = new Exception[1];
                dev.blackmarlin.core.query.QueryLog.run(queries, () -> {
                    try {
                        result[0] = work.call();
                    } catch (Exception e) {
                        failure[0] = e;
                    }
                });
                if (failure[0] != null) {
                    throw failure[0];
                }
                @SuppressWarnings("unchecked")
                T value = (T) result[0];
                return value;
            });
        } finally {
            ctx.cleanup();
            inFlight.decrementAndGet();
        }
    }

    private void process(DefaultContext ctx) {
        try {
            runChain(ctx, global, 0, this::route);
        } catch (Throwable error) {
            handleError(error, ctx);
        }
    }

    /** Sends a change that succeeded to listening clients; the answer is already decided, so a failure is only logged. */
    private void tellClients(DefaultContext ctx) {
        LiveChanges changes = liveChanges;
        if (changes == null) {
            return;
        }
        try {
            changes.routed(ctx);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Live changes couldn't be sent for " + ctx.rawMethod() + " " + ctx.path()
                + "; clients refresh on their own schedule", e);
        }
    }

    /** Logs the request with its final status, after errors are handled, if requestLogger() ran. */
    private static void logRequest(DefaultContext ctx) {
        Long since = ctx.attribute(Middlewares.LOG_REQUEST_SINCE);
        System.Logger.Level level = Boolean.TRUE.equals(ctx.attribute(Context.QUIET))
            ? System.Logger.Level.DEBUG : System.Logger.Level.INFO;
        if (since == null || !REQUESTS.isLoggable(level)) {
            return;
        }
        int status = ctx.finalStatus();
        REQUESTS.log(level, (Object) new RequestLog(ctx.rawMethod(), ctx.path(), status,
            System.nanoTime() - since, status < 500 ? ctx.problemDetail : null, ctx.requestId(), ctx.traceId()));
    }

    private void route(Context context) throws Exception {
        DefaultContext ctx = (DefaultContext) context;
        ctx.markBaseline();
        if (ctx.badPath != null) {
            throw HttpStatusException.badRequest(ctx.badPath);
        }
        if (ctx.method() == null) {
            throw new HttpStatusException(405, "Method not supported");
        }
        var match = router.match(ctx.method(), ctx.path());
        if (match.isEmpty()) {
            List<HttpMethod> allowed = router.methodsFor(ctx.path());
            if (!allowed.isEmpty()) {
                ctx.header("Allow", allowed.stream().map(Enum::name).collect(Collectors.joining(", ")));
                throw new HttpStatusException(405, ctx.method() + " is not allowed on " + ctx.path());
            }
            throw HttpStatusException.notFound("No route for " + ctx.method() + " " + ctx.path());
        }
        ctx.pathParams(match.get().params());
        Route route = match.get().route();
        ctx.route(route);
        List<Interceptor> interceptors = interceptorsFor(route);
        Handler handler = interceptors.isEmpty() ? route.handler() : c -> intercept(ctx, route, interceptors, 0);
        runChain(ctx, route.middlewares(), 0, handler);
    }

    /**
     * Rate limits first, so refused requests do no work; then idempotency, so it stores and
     * replays the response the other interceptors produced; then global interceptors and the
     * route's own.
     */
    private List<Interceptor> interceptorsFor(Route route) {
        if ((globalInterceptors.isEmpty() || route.internal()) && route.interceptors().size() < 2) {
            return route.interceptors();
        }
        List<Interceptor> chain = new ArrayList<>();
        route.interceptors().stream().filter(RateLimitInterceptor.class::isInstance).forEach(chain::add);
        route.interceptors().stream().filter(IdempotencyInterceptor.class::isInstance).forEach(chain::add);
        if (!route.internal()) {
            chain.addAll(globalInterceptors);
        }
        route.interceptors().stream()
            .filter(i -> !(i instanceof RateLimitInterceptor) && !(i instanceof IdempotencyInterceptor))
            .forEach(chain::add);
        return chain;
    }

    private static final Object NOT_CALLED = new Object();

    /** Runs interceptor {@code index} around the rest; see {@link Interceptor} for how results apply. */
    private static Object intercept(DefaultContext ctx, Route route, List<Interceptor> chain, int index)
        throws Exception {
        if (index == chain.size()) {
            route.handler().handle(ctx);
            return ctx.jsonValue();
        }
        Object[] inner = {NOT_CALLED};
        Object out = chain.get(index).intercept(new Invocation(ctx, route, () -> {
            inner[0] = intercept(ctx, route, chain, index + 1);
            return inner[0];
        }));
        boolean replaced = inner[0] == NOT_CALLED ? out != null : out != inner[0];
        if (replaced) {
            ctx.json(out);
        }
        return out;
    }

    private static void runChain(Context ctx, List<Middleware> chain, int index, Handler handler) throws Exception {
        if (index == chain.size()) {
            handler.handle(ctx);
            return;
        }
        chain.get(index).handle(ctx, () -> runChain(ctx, chain, index + 1, handler));
    }

    private void handleError(Throwable error, DefaultContext ctx) {
        Throwable cause = error;
        while (cause instanceof java.lang.reflect.InvocationTargetException || cause instanceof java.util.concurrent.ExecutionException) {
            if (cause.getCause() == null) {
                break;
            }
            cause = cause.getCause();
        }
        var mapped = errors == null ? java.util.Optional.<dev.blackmarlin.core.errors.ErrorAnswer>empty() : errors.answer(cause);
        if (mapped.isPresent()) {
            dev.blackmarlin.core.errors.ErrorAnswer answer = mapped.get();
            if (answer.status() >= 500) {
                LOG.log(System.Logger.Level.WARNING, ctx.method() + " " + ctx.path() + " answered " + answer.status() + " for "
                    + cause.getClass().getName() + ": " + cause.getMessage());
            }
            send(ctx, answer.status(), Problem.of(answer));
            return;
        }
        if (cause instanceof ValidationException invalid) {
            Map<String, Object> problem = Problem.of(invalid.status(), invalid.getMessage());
            problem.put("errors", invalid.violations().stream()
                .map(v -> Map.of("field", v.field(), "message", v.message()))
                .toList());
            send(ctx, invalid.status(), problem);
            return;
        }
        if (cause instanceof HttpStatusException http) {
            if (http.responseStatus() >= 500) {
                LOG.log(System.Logger.Level.WARNING, ctx.method() + " " + ctx.path() + " answered " + http.responseStatus() + ": " + http.getMessage());
            }
            sendProblem(ctx, http.responseStatus(), exposeErrors ? http.getMessage() : http.detail());
            return;
        }
        if (errorHandler != null) {
            try {
                ctx.reset();
                errorHandler.handle(cause, ctx);
                if (ctx.responded()) {
                    return;
                }
            } catch (Throwable handlerFailure) {
                cause.addSuppressed(handlerFailure);
            }
        }
        var down = dev.blackmarlin.core.errors.DatabaseException.unavailableIn(cause);
        if (down.isPresent()) {
            LOG.log(System.Logger.Level.WARNING, ctx.method() + " " + ctx.path() + " answered 503: " + down.get().store()
                + " is unavailable: " + down.get().getMessage());
            ctx.header("Retry-After", databaseRetryAfter);
            sendProblem(ctx, 503, exposeErrors ? down.get().getMessage() : DATABASE_UNAVAILABLE);
            return;
        }
        LOG.log(System.Logger.Level.ERROR, "Unhandled error on " + ctx.method() + " " + ctx.path(), cause);
        sendProblem(ctx, 500, exposeErrors ? cause.toString() : "Unexpected error. See the server log.");
    }

    private static void sendProblem(DefaultContext ctx, int status, String detail) {
        send(ctx, status, Problem.of(status, detail));
    }

    private static void send(DefaultContext ctx, int status, Map<String, Object> problem) {
        ctx.problemDetail = (String) problem.get("detail");
        String traceId = ctx.traceId();
        if (traceId != null) {
            problem.put("traceId", traceId);   // a user's error report leads straight to the logs
        }
        ctx.status(status);
        ctx.header("Content-Type", Problem.CONTENT_TYPE);
        ctx.json(problem);
    }
}
