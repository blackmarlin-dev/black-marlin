package dev.blackmarlin.gateway;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.http.TrustedProxies;
import dev.blackmarlin.client.Http1;
import dev.blackmarlin.core.spi.Feature;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes the app a gateway (ADR 0066): requests matching a route under
 * {@code marlin.gateway.routes} are checked against its {@code access} and sent to its upstream,
 * with bodies streamed both ways. Other requests reach the app's own routes as usual.
 */
public final class GatewayFeature implements Feature {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.gateway");
    /** Instances a request tries when connections are refused; each costs up to the connect timeout. */
    static final int CONNECT_TRIES = 3;
    /** Hop-by-hop headers (RFC 9110, section 7.6.1), and those the HTTP client sets itself. */
    private static final Set<String> NOT_FORWARDED = Set.of("connection", "keep-alive", "proxy-authenticate",
        "proxy-authorization", "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length",
        "expect", "http2-settings");
    static final String MAX_BODY_SIZE = "marlin.gateway.max-body-size";
    private static final long DEFAULT_MAX_BODY = 100L * 1024 * 1024;
    /** Paths the app keeps for itself, whatever the routes say. */
    private static final List<String> OWN = List.of("/health", "/_marlin");

    private TrustedProxies proxies = TrustedProxies.NONE;
    /** Each route's filters, found among the app's providers on its first request, when they all exist. */
    private final Map<String, List<GatewayFilter>> filters = new ConcurrentHashMap<>();

    @Override
    public String name() {
        return "gateway";
    }

    @Override
    public void install(MarlinApp app) {
        List<GatewayRoute> routes = GatewayRoute.fromConfig(app.config());
        if (routes.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "marlin-gateway is on the classpath, but marlin.gateway.routes is empty, so this"
                + " app sends nothing upstream. Add routes, or remove marlin-gateway.");
            return;
        }
        // Blocking on the caller's virtual thread: the JDK's HttpClient handed each request to its selector thread
        // and back, and most of a proxied request's CPU went on those hand-offs.
        Http1 http = new Http1(
            app.config().getDuration("marlin.gateway.connect-timeout", Duration.ofSeconds(5)),
            app.config().getDuration("marlin.gateway.idle-timeout", Duration.ofSeconds(4)),
            app.config().getInt("marlin.gateway.max-idle-connections", 256));
        long maxBody = app.config().getSize(MAX_BODY_SIZE, DEFAULT_MAX_BODY);
        proxies = TrustedProxies.fromConfig(app.config());
        Map<GatewayRoute, Middleware> checks = new IdentityHashMap<>();
        for (GatewayRoute route : routes) {
            if (route.access() != null) {
                checks.put(route, app.access(route.access()));
            }
        }
        app.use((ctx, next) -> {
            GatewayRoute route = match(routes, ctx);
            if (route == null) {
                next.run();
                return;
            }
            Middleware check = checks.get(route);
            if (check == null) {
                proxy(app, http, route, ctx, maxBody);
            } else {
                check.handle(ctx, () -> proxy(app, http, route, ctx, maxBody));
            }
        });
    }

    private static GatewayRoute match(List<GatewayRoute> routes, Context ctx) {
        String path = ctx.path();
        for (String own : OWN) {
            if (path.equals(own) || path.startsWith(own + "/")) {
                return null;
            }
        }
        for (GatewayRoute route : routes) {
            if (route.matches(ctx.method(), path)) {
                return route;
            }
        }
        return null;
    }

    private void proxy(MarlinApp app, Http1 http, GatewayRoute route, Context ctx, long maxBody) throws Exception {
        GatewayExchange exchange = new GatewayExchange(route.name(), ctx, GatewayRoute.strip(ctx.rawPath(), route.stripPrefix()));
        Set<String> listed = connectionTokens(ctx);
        for (String name : ctx.headerNames()) {
            String key = name.toLowerCase(Locale.ROOT);
            if (NOT_FORWARDED.contains(key) || listed.contains(key) || key.startsWith("x-forwarded-") || key.equals("forwarded")
                || (key.equals("authorization") && !route.forwardAuthorization())) {
                continue;
            }
            for (String value : ctx.headers(name)) {
                exchange.add(name, value);
            }
        }
        forwarded(ctx, exchange, proxies);
        List<GatewayFilter> chain = filters.computeIfAbsent(route.name(), name -> filters(app, route));
        run(chain, 0, exchange, () -> send(http, route, exchange, maxBody));
    }

    private static void run(List<GatewayFilter> filters, int at, GatewayExchange exchange, GatewayFilter.Next last)
        throws Exception {
        if (at == filters.size()) {
            last.run();
            return;
        }
        filters.get(at).handle(exchange, () -> run(filters, at + 1, exchange, last));
    }

    /** The filters the app provides for this route, in order. */
    private static List<GatewayFilter> filters(MarlinApp app, GatewayRoute route) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<GatewayFilter> out = new ArrayList<>();
        for (Object provided : app.container().all().values()) {
            if (provided instanceof GatewayFilter filter && seen.add(filter)
                && (filter.routes().isEmpty() || filter.routes().contains(route.name()))) {
                out.add(filter);
            }
        }
        out.sort(Comparator.comparingInt(GatewayFilter::order));
        return out;
    }

    /**
     * {@code X-Forwarded-For}, {@code -Proto} and {@code -Host}, and the request id. Incoming
     * forwarding headers are kept only when they came through a trusted proxy, as the app itself
     * reads them ({@code marlin.server.trusted-proxies}).
     */
    private static void forwarded(Context ctx, GatewayExchange exchange, TrustedProxies proxies) {
        boolean trusted = proxies.trusts(ctx.remoteAddress());
        List<String> incoming = trusted ? ctx.headers("X-Forwarded-For") : List.of();
        String chain = incoming.isEmpty() ? "" : String.join(", ", incoming) + ", ";
        exchange.header("X-Forwarded-For", chain + ctx.remoteAddress());
        exchange.header("X-Forwarded-Proto", trusted ? ctx.header("X-Forwarded-Proto").orElse("http") : "http");
        ctx.header("Host").ifPresent(host -> exchange.header("X-Forwarded-Host",
            trusted ? ctx.header("X-Forwarded-Host").orElse(host) : host));
        exchange.header("X-Request-Id", ctx.requestId());
        var trace = ctx.trace();
        if (trace != null) {
            // The gateway is a hop of the trace: the service's parent is the gateway's span, not the caller's.
            exchange.header(dev.blackmarlin.core.tracing.TraceContext.TRACEPARENT, trace.traceparent());
            if (trace.traceState() != null) {
                exchange.header(dev.blackmarlin.core.tracing.TraceContext.TRACESTATE, trace.traceState());
            } else {
                exchange.removeHeader(dev.blackmarlin.core.tracing.TraceContext.TRACESTATE);
            }
        }
    }

    /** Headers named in {@code Connection}, which are hop-by-hop too. */
    private static Set<String> connectionTokens(Context ctx) {
        return tokens(ctx.headers("Connection"));
    }

    /** The comma-separated names in {@code Connection} headers, lowercase; repeats are fine. */
    private static Set<String> tokens(List<String> values) {
        Set<String> names = new java.util.HashSet<>();
        for (String value : values) {
            for (String name : value.split(",")) {
                if (!name.isBlank()) {
                    names.add(name.strip().toLowerCase(Locale.ROOT));
                }
            }
        }
        return names;
    }

    private static void send(Http1 http, GatewayRoute route, GatewayExchange exchange, long maxBody) throws Exception {
        Context ctx = exchange.context();
        long length = ctx.header("Content-Length").map(GatewayFeature::number).orElse(-1L);
        boolean decoded = encoded(ctx);
        InputStream body = body(ctx, exchange, maxBody, length, decoded);
        List<URI> tried = new ArrayList<>();
        URI instance = route.upstream().pick(tried);
        Http1.Response response;
        try {
            while (true) {
                // The path and query go as the caller encoded them: re-encoding could change what the service reads.
                URI uri = GatewayRoute.target(instance, exchange.path(), ctx.rawQuery());
                String target = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
                try {
                    // A body the app decompressed goes chunked, since its length isn't known.
                    response = http.send(new Http1.Request(ctx.method().name(), instance, target, exchange.headers(),
                        body, decoded ? -1 : length, route.timeout()));
                    break;
                } catch (Http1.ConnectFailed e) {
                    // Nothing was sent, so any request, a POST too, can go to another instance.
                    route.upstream().eject(instance);
                    tried.add(instance);
                    URI next = tried.size() < CONNECT_TRIES ? route.upstream().pick(tried) : null;
                    if (next == null || tried.contains(next)) {
                        throw unreachable(route, tried, e.getMessage());
                    }
                    LOG.log(System.Logger.Level.INFO, route.upstream().service() + " at " + instance + ": "
                        + e.getMessage() + "; trying " + next + ".");
                    instance = next;
                }
            }
        } catch (SocketTimeoutException e) {
            LOG.log(System.Logger.Level.WARNING, route.upstream().service() + " at " + instance + " didn't answer within "
                + words(route.timeout()) + ". Raise " + GatewayRoute.PREFIX + route.name() + ".timeout, or find out why it's"
                + " slow.");
            throw new HttpStatusException(504, route.upstream().service() + " didn't answer in time.");
        } catch (Http1.InvalidResponse e) {
            throw unreachable(route, instance, "its answer isn't valid HTTP/1.1: " + e.getMessage());
        } catch (IOException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof HttpStatusException refused) {
                    throw refused;   // reading the caller's body failed, such as one over max-body-size: their fault, not the upstream's
                }
            }
            throw unreachable(route, instance, "the connection failed: " + reason(e));
        }
        try {
            respond(ctx, response);
        } catch (Exception | Error e) {
            response.close();   // the answer never reached the caller: its connection can't be reused
            throw e;
        }
    }

    /** The caller's body, streamed, or null for a request without one. */
    private static InputStream body(Context ctx, GatewayExchange exchange, long maxBody, long length, boolean decoded) {
        boolean chunked = ctx.header("Transfer-Encoding").isPresent();
        if (length <= 0 && !chunked) {
            return null;
        }
        if (decoded) {
            // The app's body stream is the decompressed body (marlin.server.compression.requests), so it goes as it is.
            exchange.removeHeader("Content-Encoding");
        }
        return ctx.bodyStream(maxBody, MAX_BODY_SIZE);
    }

    /** Whether the caller's body is compressed, which the app's body stream undoes. */
    private static boolean encoded(Context ctx) {
        return ctx.header("Content-Encoding").filter(e -> !e.isBlank() && !e.equalsIgnoreCase("identity")).isPresent();
    }

    private static void respond(Context ctx, Http1.Response response) throws Exception {
        int status = response.status();
        ctx.status(status);
        Set<String> listed = new java.util.HashSet<>();
        for (Http1.Header header : response.headers()) {
            if (header.name().equalsIgnoreCase("connection")) {
                listed.addAll(tokens(List.of(header.value())));
            }
        }
        // Repeated headers fold into one, as RFC 9110 allows for every header but Set-Cookie.
        Map<String, String> folded = new java.util.LinkedHashMap<>();
        Map<String, String> names = new java.util.HashMap<>();
        String contentType = null;
        for (Http1.Header header : response.headers()) {
            String key = header.name().toLowerCase(Locale.ROOT);
            if (NOT_FORWARDED.contains(key) || listed.contains(key)) {
                continue;
            }
            if (key.equals("content-type")) {
                if (contentType == null) {
                    contentType = header.value();
                }
            } else if (key.equals("set-cookie")) {
                ctx.setCookieHeader(header.value());
            } else {
                names.putIfAbsent(key, header.name());
                folded.merge(key, header.value(), (a, b) -> a + ", " + b);
            }
        }
        for (Map.Entry<String, String> header : folded.entrySet()) {
            ctx.header(names.get(header.getKey()), header.getValue());
        }
        String type = contentType == null ? "application/octet-stream" : contentType;
        InputStream in = response.body();
        if (ctx.method() == HttpMethod.HEAD || status == 204 || status == 304) {
            in.close();
            ctx.bytes(new byte[0], type);
            return;
        }
        ctx.download(Download.stream(type, response.length(), out -> {
            try (in) {
                in.transferTo(out);
            }
        }));
    }

    private static long number(String text) {
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * A 502 for the caller, who isn't told the upstream's address; the log has it, with the fix.
     */
    private static HttpStatusException unreachable(GatewayRoute route, URI instance, String why) {
        return unreachable(route, List.of(instance), why);
    }

    private static HttpStatusException unreachable(GatewayRoute route, List<URI> tried, String why) {
        String at = tried.stream().map(URI::toString).collect(java.util.stream.Collectors.joining(", "));
        LOG.log(System.Logger.Level.WARNING, "The gateway couldn't reach " + route.upstream().service() + " at " + at
            + ": " + why + ". Check that it's running and that " + GatewayRoute.PREFIX + route.name() + ".to points at it.");
        return new HttpStatusException(502, "The gateway couldn't reach " + route.upstream().service() + ".");
    }

    private static String reason(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static String words(Duration d) {
        return d.toMillis() % 1000 == 0 ? d.toSeconds() + "s" : d.toMillis() + "ms";
    }
}
