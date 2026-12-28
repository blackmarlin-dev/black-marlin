package dev.blackmarlin.client;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.RequestScope;
import dev.blackmarlin.core.query.QueryLog;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;

/**
 * An HTTP client for calling other services. Build one per service and share it: it keeps its
 * connections open between calls. Calls to {@code http://} go over HTTP/1.1 on the calling
 * thread ({@link Http1}); {@code https://} and calls through a proxy go through
 * {@code java.net.http}, with HTTP/2.
 *
 * <pre>{@code
 * Http github = Http.builder()
 *     .baseUrl("https://api.github.com")
 *     .header("Accept", "application/vnd.github+json")
 *     .bearer(token)
 *     .build();
 *
 * Repo repo = github.get("/repos/{owner}/{repo}", "octocat", "hello-world").json(Repo.class);
 * Issue issue = github.post("/repos/{owner}/{repo}/issues", owner, repo).body(newIssue).json(Issue.class);
 * }</pre>
 *
 * <p>Calls block, which is cheap on the virtual thread every request runs on; use
 * {@code Async.async(() -> ...)} to make several at once. Inside a request, each call sends the
 * request's {@code X-Request-Id} along and is shown in the Dev UI's timeline. Calls that are safe
 * to repeat are retried ({@link Retry}); statuses outside 2xx are thrown as
 * {@link HttpCallException.Status}.
 */
public final class Http implements AutoCloseable, dev.blackmarlin.core.metrics.MetricsSource {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.client");
    private static final Set<String> IDEMPOTENT = Set.of("GET", "HEAD", "OPTIONS", "PUT", "DELETE");
    private static final Set<Integer> RETRIED = Set.of(429, 502, 503, 504);
    /** Answers that say an instance, not the request, is the problem: it's skipped for a while. */
    private static final Set<Integer> GATEWAY = Set.of(502, 503, 504);
    /** How much of a streamed error body is read for the exception. */
    private static final int ERROR_BODY = 64 * 1024;

    private final String name;
    // Set when the app registers metrics; calls made before that aren't timed.
    private volatile dev.blackmarlin.core.metrics.Metrics metrics;
    private final URI base;
    // Set for marlin.clients.<name>.service or .urls: each attempt picks one of these instead of base.
    private final Instances instances;
    private final Map<String, List<String>> headers;
    private final Supplier<String> authorization;
    private final Duration timeout;
    private final Duration connectTimeout;
    private final Retry retry;
    private final long maxBody;
    private final boolean forwardAuthorization;
    private final boolean forwardRequestId;
    private final List<Interceptor> interceptors;
    private final java.net.http.HttpClient.Version version;
    private final java.net.http.HttpClient client;
    private final Http1 http1;
    /** Whether the default proxy selector sends a host's calls direct, by host and port. */
    private final Map<String, Boolean> direct = new java.util.concurrent.ConcurrentHashMap<>();
    /** Headers the client writes itself, as java.net.http does; the message for both paths names the fix. */
    private static final Set<String> RESTRICTED = Set.of("connection", "content-length", "expect", "host", "upgrade");
    private static final int MAX_REDIRECTS = 5;

    private Http(Builder b) {
        this.name = b.name;
        this.base = b.base;
        this.instances = b.instances;
        this.headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        this.headers.putAll(b.headers);
        this.authorization = b.authorization;
        this.timeout = b.timeout;
        this.connectTimeout = b.connectTimeout;
        this.retry = b.retry;
        this.maxBody = b.maxBody;
        this.forwardAuthorization = b.forwardAuthorization;
        this.forwardRequestId = b.forwardRequestId;
        this.interceptors = List.copyOf(b.interceptors);
        this.version = b.version;
        var builder = java.net.http.HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(java.net.http.HttpClient.Redirect.NORMAL);
        if (ProxySelector.getDefault() != null) {
            builder.proxy(ProxySelector.getDefault());
        }
        if (b.sslContext != null) {
            builder.sslContext(b.sslContext);
        }
        this.client = builder.build();
        this.http1 = new Http1(connectTimeout, Duration.ofSeconds(4), 256);
    }

    /** A client with the defaults and no base URL: calls pass full URLs. */
    public static Http create() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The client named {@code name}, from {@code marlin.clients.<name>.*}. See {@link Builder#fromConfig}. */
    public static Http fromConfig(Config config, String name) {
        return builder().fromConfig(config, name).build();
    }

    /** Starts a GET. {@code values} fill the path's {@code {placeholders}} in order. */
    public Call get(String path, Object... values) {
        return request("GET", path, values);
    }

    public Call post(String path, Object... values) {
        return request("POST", path, values);
    }

    public Call put(String path, Object... values) {
        return request("PUT", path, values);
    }

    public Call patch(String path, Object... values) {
        return request("PATCH", path, values);
    }

    public Call delete(String path, Object... values) {
        return request("DELETE", path, values);
    }

    public Call head(String path, Object... values) {
        return request("HEAD", path, values);
    }

    /** Starts a call with any method. A path that starts with http:// or https:// is used as is. */
    public Call request(String method, String path, Object... values) {
        return new Call(this, method.toUpperCase(java.util.Locale.ROOT), path, values);
    }

    /** The client's name, or null. */
    public String name() {
        return name;
    }

    /** The base URL, or null, also when calls are spread over a service's instances. */
    public URI baseUrl() {
        return base;
    }

    /** The service whose instances this client calls, or null when it calls one base URL. */
    public String service() {
        return instances == null ? null : instances.service();
    }

    @Override
    public void close() {
        http1.close();
        client.close();
    }

    @Override
    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        this.metrics = metrics;
    }

    /** Times a finished call under the client's name (or its host), by status class; -1 is no answer. */
    private void timeCall(long nanos, int status) {
        dev.blackmarlin.core.metrics.Metrics m = metrics;
        if (m == null) {
            return;
        }
        String client = name != null ? name : base != null && base.getHost() != null ? base.getHost() : "unnamed";
        String outcome = status < 0 ? "error" : status >= 100 && status < 600 ? (status / 100) + "xx" : "other";
        m.timer("http.client.requests", "Calls to other services, by client and status class; error is no answer",
            "client", client, "status", outcome).recordNanos(nanos);
    }

    // ---------------------------------------------------------------- sending

    Response execute(Call call, boolean streaming) {
        String method = call.method();
        Map<String, List<String>> sent = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        sent.putAll(headers);
        if (authorization != null) {
            sent.put("Authorization", List.of(authorization.get()));
        }
        RequestScope.find().ifPresent(ctx -> {
            if (forwardRequestId) {
                sent.putIfAbsent("X-Request-Id", List.of(ctx.requestId()));
            }
            if (forwardAuthorization) {
                ctx.header("Authorization").ifPresent(value -> sent.putIfAbsent("Authorization", List.of(value)));
            }
        });
        // The trace goes on to the service called, from a request or a consumer or job that continued one (ADR 0076).
        dev.blackmarlin.core.tracing.TraceContext.current().ifPresent(trace -> {
            sent.putIfAbsent(dev.blackmarlin.core.tracing.TraceContext.TRACEPARENT, List.of(trace.traceparent()));
            if (trace.traceState() != null) {
                sent.putIfAbsent(dev.blackmarlin.core.tracing.TraceContext.TRACESTATE, List.of(trace.traceState()));
            }
        });
        sent.putAll(call.headers());
        Retry retries = call.retry() != null ? call.retry() : retry;
        Duration wait = call.timeout() != null ? call.timeout() : timeout;
        boolean safe = IDEMPOTENT.contains(method) || sent.containsKey("Idempotency-Key");
        long began = System.nanoTime();
        String pathAndQuery = call.pathAndQuery();
        boolean spread = instances != null && !absolute(pathAndQuery);
        List<URI> tried = new ArrayList<>();
        URI uri = spread ? null : call.uri();
        String target = spread ? instances.service() + pathAndQuery : target(uri);
        for (int attempt = 0; ; attempt++) {
            URI instance = null;
            if (spread) {
                try {
                    instance = instances.pick(tried);
                } catch (IllegalStateException e) {
                    QueryLog.recordCall(method, target, System.nanoTime() - began, -1);
                    timeCall(System.nanoTime() - began, -1);
                    throw new HttpCallException.Unreachable(method, target, name, e);
                }
                tried.add(instance);
                uri = resolve(instance, pathAndQuery);
                target = target(uri);
            }
            OutgoingRequest request = new OutgoingRequest(method, uri, sent, call.body(), attempt);
            Response response;
            try {
                response = proceed(0, request, wait, streaming);
            } catch (HttpCallException.Timeout | HttpCallException.Unreachable e) {
                if (instance != null) {
                    instances.eject(instance);
                }
                boolean neverSent = e.getCause() instanceof ConnectException || e.getCause() instanceof HttpConnectTimeoutException
                    || e.getCause() instanceof Http1.ConnectFailed;
                if (attempt < retries.retries() && (safe || neverSent)) {
                    pause(retries.backoff(attempt + 1), method, target, e.getMessage(), attempt + 1, retries);
                    continue;
                }
                QueryLog.recordCall(method, target, System.nanoTime() - began, -1);
                timeCall(System.nanoTime() - began, -1);
                throw e;
            } catch (RuntimeException e) {
                QueryLog.recordCall(method, target, System.nanoTime() - began, -1);
                timeCall(System.nanoTime() - began, -1);
                throw e;
            }
            response.method = method;
            response.target = target;
            response.client = name;
            if (instance != null && GATEWAY.contains(response.status())) {
                instances.eject(instance);
            }
            if (!response.ok() && safe && RETRIED.contains(response.status()) && attempt < retries.retries()) {
                Optional<Duration> after = Response.retryAfter(response.headers());
                if (after.isEmpty() || after.get().compareTo(retries.maxDelay()) <= 0) {
                    response.close();
                    int retry = attempt + 1;
                    pause(after.orElseGet(() -> retries.backoff(retry)), method, target,
                        "answered " + response.status(), attempt + 1, retries);
                    continue;
                }
            }
            long took = System.nanoTime() - began;
            QueryLog.recordCall(method, target, took, response.status());
            timeCall(took, response.status());
            if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
                LOG.log(System.Logger.Level.DEBUG, method + " " + target + " -> " + response.status() + " in " + show(Duration.ofNanos(took)));
            }
            return response;
        }
    }

    private Response proceed(int index, OutgoingRequest request, Duration wait, boolean streaming) {
        if (index == interceptors.size()) {
            return transport(request, wait, streaming);
        }
        Response response = interceptors.get(index).intercept(request, next -> proceed(index + 1, next, wait, streaming));
        if (response == null) {
            throw new IllegalStateException("An interceptor on " + describe() + " returned null. Return chain.proceed(request),"
                + " or a Response of your own.");
        }
        return response;
    }

    private Response transport(OutgoingRequest out, Duration wait, boolean streaming) {
        if (plain(out.uri())) {
            return plainTransport(out, wait, streaming);
        }
        return jdkTransport(out, wait, streaming);
    }

    /** An http:// call that goes direct, on HTTP/1.1: it goes on the calling thread. */
    private boolean plain(URI uri) {
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
            || (version != null && version != java.net.http.HttpClient.Version.HTTP_1_1)) {
            return false;
        }
        ProxySelector selector = ProxySelector.getDefault();
        if (selector == null) {
            return true;
        }
        return direct.computeIfAbsent(uri.getHost() + ":" + uri.getPort(), k -> {
            List<java.net.Proxy> proxies = selector.select(uri);
            return proxies.isEmpty() || proxies.getFirst().type() == java.net.Proxy.Type.DIRECT;
        });
    }

    /**
     * Sends over {@link Http1}: blocking on this thread, following redirects as java.net.http's
     * {@code Redirect.NORMAL} does, and unpacking gzip.
     */
    private Response plainTransport(OutgoingRequest out, Duration wait, boolean streaming) {
        String method = out.method();
        URI uri = out.uri();
        byte[] body = out.body();
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        boolean gzip = true;
        for (Map.Entry<String, List<String>> header : out.headers().entrySet()) {
            String key = header.getKey().toLowerCase(java.util.Locale.ROOT);
            if (RESTRICTED.contains(key)) {
                throw new IllegalArgumentException("The header " + header.getKey() + " can't be set on " + method + " "
                    + target(uri) + ": the HTTP client sets it itself. Remove it.");
            }
            gzip &= !key.equals("accept-encoding");
            headers.put(header.getKey(), header.getValue());
        }
        // Asks for gzip and unpacks it, unless the caller chose an Accept-Encoding of their own (ADR 0052).
        if (gzip) {
            headers.put("Accept-Encoding", List.of("gzip"));
        }
        long deadline = System.nanoTime() + wait.toNanos();
        for (int hops = 0; ; hops++) {
            String target = target(uri);
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            String requestTarget = uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
            Http1.Response response;
            try {
                response = http1.send(new Http1.Request(method, uri, requestTarget, headers,
                    body == null ? null : new java.io.ByteArrayInputStream(body), body == null ? -1 : body.length, wait,
                    deadline));
            } catch (Http1.ConnectFailed e) {
                if (e.getCause() instanceof java.net.SocketTimeoutException) {
                    throw new HttpCallException.Timeout(method, target, name, connectTimeout, true, e);
                }
                throw new HttpCallException.Unreachable(method, target, name, e);
            } catch (java.net.SocketTimeoutException e) {
                throw new HttpCallException.Timeout(method, target, name, wait, false, e);
            } catch (IOException e) {
                throw failure(method, target, e, wait);
            }
            int status = response.status();
            Optional<String> location = redirect(status, response.headers());
            if (location.isPresent() && hops + 1 < MAX_REDIRECTS) {
                URI next;
                try {
                    next = uri.resolve(URI.create(location.get()));
                } catch (IllegalArgumentException e) {
                    close(response);
                    throw new HttpCallException.Unreachable(method, target, name,
                        new IOException("it redirected to " + location.get() + ", which isn't a URL", e));
                }
                String scheme = next.getScheme() == null ? "" : next.getScheme();
                if (scheme.equalsIgnoreCase(uri.getScheme()) || scheme.equalsIgnoreCase("https")) {
                    close(response);
                    String redirected = status == 303 || ((status == 301 || status == 302) && method.equals("POST"))
                        ? "GET" : method;
                    if (!redirected.equals(method)) {
                        body = null;
                    }
                    method = redirected;
                    uri = next;
                    if (!plain(uri)) {
                        Duration left = Duration.ofNanos(Math.max(1, deadline - System.nanoTime()));
                        return jdkTransport(new OutgoingRequest(method, uri, out.headers(), body, out.attempt()), left, streaming);
                    }
                    continue;
                }
            }
            Map<String, List<String>> received = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Http1.Header header : response.headers()) {
                received.computeIfAbsent(header.name(), k -> new ArrayList<>(1)).add(header.value());
            }
            boolean packed = gzip && gzipped(received);
            try {
                if (streaming) {
                    response.withoutTimeout();   // the timeout covered the wait for the answer to begin, as stream() says
                    return packed && response.length() != 0
                        ? Response.streamed(status, unpacked(received), new java.util.zip.GZIPInputStream(response.body(), 8192))
                        : Response.streamed(status, received, response.body());
                }
                byte[] bytes = readLimited(response, maxBody);
                if (packed && bytes.length > 0) {
                    return Response.of(status, unpacked(received), gunzip(bytes, maxBody));
                }
                return Response.of(status, received, bytes);
            } catch (java.net.SocketTimeoutException e) {
                close(response);
                throw new HttpCallException.Timeout(method, target, name, wait, false, e);
            } catch (IOException e) {
                close(response);
                throw failure(method, target, e, wait);
            }
        }
    }

    /** The Location of an answer java.net.http's {@code Redirect.NORMAL} follows. */
    private static Optional<String> redirect(int status, List<Http1.Header> headers) {
        if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
            return Optional.empty();
        }
        for (Http1.Header header : headers) {
            if (header.name().equalsIgnoreCase("Location")) {
                return Optional.of(header.value());
            }
        }
        return Optional.empty();
    }

    private static byte[] readLimited(Http1.Response response, long max) throws IOException {
        if (response.length() > max) {
            close(response);
            throw new TooLarge(max);
        }
        try (InputStream in = response.body()) {
            int expected = response.length() >= 0 ? (int) response.length() : 256;
            ByteArrayOutputStream out = new ByteArrayOutputStream(expected);
            byte[] chunk = new byte[8192];
            long seen = 0;
            for (int n; (n = in.read(chunk)) > 0; ) {
                seen += n;
                if (seen > max) {
                    throw new TooLarge(max);
                }
                out.write(chunk, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void close(Http1.Response response) {
        try {
            response.close();
        } catch (IOException ignored) {
            // the connection is being dropped anyway
        }
    }

    private Response jdkTransport(OutgoingRequest out, Duration wait, boolean streaming) {
        String method = out.method();
        String target = target(out.uri());
        HttpRequest.Builder builder = HttpRequest.newBuilder(out.uri()).timeout(wait)
            .version(version != null ? version : "https".equalsIgnoreCase(out.uri().getScheme())
                ? java.net.http.HttpClient.Version.HTTP_2 : java.net.http.HttpClient.Version.HTTP_1_1)
            .method(method, out.body() == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(out.body()));
        // Asks for gzip and unpacks it, unless the caller chose an Accept-Encoding of their own (ADR 0052).
        boolean gzip = out.headers().keySet().stream().noneMatch(h -> h.equalsIgnoreCase("Accept-Encoding"));
        if (gzip) {
            builder.header("Accept-Encoding", "gzip");
        }
        out.headers().forEach((header, values) -> values.forEach(value -> {
            try {
                builder.header(header, value);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("The header " + header + " can't be set on " + method + " " + target
                    + ": the HTTP client sets it itself. Remove it.", e);
            }
        }));
        HttpRequest request = builder.build();
        try {
            if (streaming) {
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                if (gzip && gzipped(response.headers().map())) {
                    return Response.streamed(response.statusCode(), unpacked(response.headers().map()),
                        new java.util.zip.GZIPInputStream(response.body(), 8192));
                }
                return Response.streamed(response.statusCode(), response.headers().map(), response.body());
            }
            CompletableFuture<HttpResponse<byte[]>> pending = client.sendAsync(request, limited(maxBody));
            try {
                HttpResponse<byte[]> response = pending.get(wait.toNanos(), TimeUnit.NANOSECONDS);
                if (gzip && gzipped(response.headers().map()) && response.body().length > 0) {
                    return Response.of(response.statusCode(), unpacked(response.headers().map()), gunzip(response.body(), maxBody));
                }
                return Response.of(response.statusCode(), response.headers().map(), response.body());
            } catch (java.util.concurrent.TimeoutException e) {
                pending.cancel(true);
                throw new HttpCallException.Timeout(method, target, name, wait, false, e);
            } catch (ExecutionException e) {
                throw failure(method, target, e.getCause(), wait);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HttpCallException.Unreachable(method, target, name, e);
        } catch (IOException e) {
            throw failure(method, target, e, wait);
        }
    }

    private HttpCallException failure(String method, String target, Throwable cause, Duration wait) {
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return switch (cause) {
            case HttpConnectTimeoutException c -> new HttpCallException.Timeout(method, target, name, connectTimeout, true, c);
            case HttpTimeoutException t -> new HttpCallException.Timeout(method, target, name, wait, false, t);
            case TooLarge big -> new HttpCallException.BadBody(method, target, name, "answered more than " + bytes(big.limit)
                + ". Call .stream() for large answers, or raise the limit with Http.builder().maxBody(...).", big);
            case java.util.zip.ZipException bad -> new HttpCallException.BadBody(method, target, name, "answered Content-Encoding:"
                + " gzip, but the body isn't valid gzip (" + bad.getMessage() + "). Set an Accept-Encoding header on the call"
                + " to receive the body as it's sent.", bad);
            default -> new HttpCallException.Unreachable(method, target, name, cause);
        };
    }

    HttpCallException statusError(Call call, Response response) {
        byte[] body;
        try (InputStream in = response.stream()) {
            body = in.readNBytes(ERROR_BODY);
        } catch (IOException e) {
            body = new byte[0];
        }
        return new HttpCallException.Status(response.method, response.target, name, response.status(), response.headers(), body);
    }

    private void pause(Duration wait, String method, String target, String why, int retry, Retry retries) {
        LOG.log(System.Logger.Level.WARNING, method + " " + target + " " + firstLine(why) + "; retry " + retry + " of "
            + retries.retries() + " in " + show(wait) + ".");
        try {
            Thread.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HttpCallException.Unreachable(method, target, name, e);
        }
    }

    // ---------------------------------------------------------------- URLs

    private static boolean absolute(String pathAndQuery) {
        return pathAndQuery.startsWith("http://") || pathAndQuery.startsWith("https://");
    }

    URI resolve(String pathAndQuery) {
        if (absolute(pathAndQuery)) {
            return URI.create(pathAndQuery);
        }
        if (base == null && instances != null) {
            return resolve(instances.list().isEmpty() ? URI.create("http://" + instances.service()) : instances.list().getFirst(),
                pathAndQuery);
        }
        if (base == null) {
            throw new IllegalStateException("The call to " + pathAndQuery + " has no host: pass a full URL such as"
                + " https://api.example.com" + (pathAndQuery.startsWith("/") ? "" : "/") + pathAndQuery
                + ", or give the client one with Http.builder().baseUrl(...).");
        }
        return resolve(base, pathAndQuery);
    }

    private static URI resolve(URI base, String pathAndQuery) {
        String root = base.toString();
        if (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        if (pathAndQuery.isEmpty()) {
            return URI.create(root);
        }
        return URI.create(root + (pathAndQuery.startsWith("/") || pathAndQuery.startsWith("?") ? "" : "/") + pathAndQuery);
    }

    /** The URL without user info or query string: safe for logs. */
    static String target(URI uri) {
        String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
        return uri.getScheme() + "://" + uri.getHost() + port + (uri.getRawPath() == null ? "" : uri.getRawPath());
    }

    /** Percent-encodes everything but unreserved characters, so values can't change the URL's shape. */
    static String encode(String value, boolean query) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~') {
                out.append(c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16))).append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
            }
        }
        return out.toString();
    }

    private String describe() {
        return name != null ? "the " + name + " client" : base != null ? "the client for " + base
            : instances != null ? "the client for " + instances.service() : "this client";
    }

    static String show(Duration d) {
        long ms = d.toMillis();
        return ms < 1000 ? ms + " ms" : ms % 1000 == 0 ? ms / 1000 + "s" : String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    private static String bytes(long n) {
        return n % (1024 * 1024) == 0 ? n / (1024 * 1024) + " MB" : n % 1024 == 0 ? n / 1024 + " KB" : n + " bytes";
    }

    private static String firstLine(String text) {
        int i = text.indexOf(". ");
        return i < 0 ? text : text.substring(0, i);
    }

    // ---------------------------------------------------------------- bounded bodies

    private static final class TooLarge extends IOException {
        final long limit;

        TooLarge(long limit) {
            super("body larger than " + limit + " bytes");
            this.limit = limit;
        }
    }

    private static boolean gzipped(Map<String, List<String>> headers) {
        return headers.entrySet().stream().anyMatch(e -> e.getKey().equalsIgnoreCase("Content-Encoding")
            && e.getValue().stream().anyMatch(v -> v.strip().equalsIgnoreCase("gzip") || v.strip().equalsIgnoreCase("x-gzip")));
    }

    /** The headers of an unpacked body: its encoding and length described the gzipped bytes. */
    private static Map<String, List<String>> unpacked(Map<String, List<String>> headers) {
        Map<String, List<String>> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.forEach((name, values) -> {
            if (!name.equalsIgnoreCase("Content-Encoding") && !name.equalsIgnoreCase("Content-Length")) {
                out.put(name, values);
            }
        });
        return out;
    }

    /** Gunzips an answer, failing once it passes {@code max} bytes unpacked. */
    private static byte[] gunzip(byte[] body, long max) throws IOException {
        try (InputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(body), 8192)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, body.length * 4));
            byte[] chunk = new byte[8192];
            long seen = 0;
            for (int n; (n = in.read(chunk)) > 0; ) {
                seen += n;
                if (seen > max) {
                    throw new TooLarge(max);
                }
                out.write(chunk, 0, n);
            }
            return out.toByteArray();
        } catch (java.io.EOFException e) {
            throw new java.util.zip.ZipException("it ends early");
        }
    }

    private static HttpResponse.BodyHandler<byte[]> limited(long max) {
        return info -> new Limited(max, info.headers().firstValueAsLong("Content-Length").orElse(-1));
    }

    /** Reads a body into memory, failing once it passes {@code max} bytes. */
    private static final class Limited implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final long max;
        private final ByteArrayOutputStream out;
        private Flow.Subscription subscription;
        private long seen;

        Limited(long max, long declared) {
            this.max = max;
            this.out = new ByteArrayOutputStream(declared > 0 && declared <= max ? (int) declared : 256);
            if (declared > max) {
                result.completeExceptionally(new TooLarge(max));
            }
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            if (result.isDone()) {
                s.cancel();
            } else {
                s.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                seen += buffer.remaining();
                if (seen > max) {
                    subscription.cancel();
                    result.completeExceptionally(new TooLarge(max));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                out.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(out.toByteArray());
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }
    }

    // ---------------------------------------------------------------- builder

    public static final class Builder {

        private String name;
        private URI base;
        private Instances instances;
        private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        private Supplier<String> authorization;
        private Duration timeout = Duration.ofSeconds(10);
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Retry retry = Retry.of(2);
        private long maxBody = 10L * 1024 * 1024;
        private boolean forwardAuthorization;
        private boolean forwardRequestId = true;
        private final List<Interceptor> interceptors = new ArrayList<>();
        private java.net.http.HttpClient.Version version;
        private SSLContext sslContext;

        private Builder() {
        }

        /**
         * Reads {@code marlin.clients.<name>.*}:
         * <ul>
         *   <li>{@code url}: the base URL, required;
         *   <li>{@code timeout} (10s) and {@code connect-timeout} (5s);
         *   <li>{@code retries} (2): see {@link Retry};
         *   <li>{@code token}: sent as {@code Authorization: Bearer <token>}; or {@code username}
         *       and {@code password} for Basic;
         *   <li>{@code oauth2.*}: tokens from the client credentials grant, see {@link OAuth2Tokens};
         *   <li>{@code headers.<Name>}: sent with every call, such as {@code headers.X-Api-Key};
         *   <li>{@code forward-authorization} (false): send the caller's own {@code Authorization}
         *       header along. Only for services you run, that accept the same tokens.
         * </ul>
         */
        public Builder fromConfig(Config config, String name) {
            this.name = name;
            String p = "marlin.clients." + name + ".";
            java.util.Optional<String> url = config.get(p + "url");
            java.util.Optional<String> service = config.get(p + "service");
            List<String> urls = config.getList(p + "urls");
            int given = (url.isPresent() ? 1 : 0) + (service.isPresent() ? 1 : 0) + (urls.isEmpty() ? 0 : 1);
            if (given == 0) {
                throw new ConfigException("The " + name + " client has no address. Set " + p + "url in application.yml, such as"
                    + " `url: ${" + env(p + "url") + ":https://api.example.com}`, or " + p + "service to call a service by name.");
            }
            if (given > 1) {
                throw new ConfigException("The " + name + " client has more than one of " + p + "url, " + p + "service and " + p
                    + "urls. Keep one: url for one address, urls for instances you list, service for a name looked up.");
            }
            Duration ejectFor = config.getDuration("marlin.discovery.eject-for", Instances.EJECT_FOR);
            if (url.isPresent()) {
                baseUrl(url.get(), p + "url");
            } else if (service.isPresent()) {
                instances = Instances.fromConfig(config, name, service.get().strip(), System.getenv());
                base = null;
            } else {
                instances = Instances.fixed(name, Instances.urls(urls, p + "urls"), ejectFor);
                base = null;
            }
            timeout = config.getDuration(p + "timeout", timeout);
            connectTimeout = config.getDuration(p + "connect-timeout", connectTimeout);
            int retries = config.getInt(p + "retries", retry.retries());
            retry = retries == retry.retries() ? retry : Retry.of(retries);
            config.get(p + "token").ifPresent(this::bearer);
            java.util.Optional<OAuth2Tokens> oauth2 = OAuth2Tokens.fromConfig(config, name);
            if (oauth2.isPresent()) {
                if (config.get(p + "token").isPresent() || config.get(p + "username").isPresent()) {
                    throw new ConfigException("The " + name + " client has both " + p + "oauth2 and a fixed token or username."
                        + " Keep one: oauth2 fetches tokens itself.");
                }
                intercept(oauth2.get().interceptor());
            }
            config.get(p + "username").ifPresent(user -> basic(user, config.getString(p + "password", "")));
            forwardAuthorization = config.getBoolean(p + "forward-authorization", forwardAuthorization);
            String headerPrefix = p + "headers.";
            for (String key : config.sources().keySet()) {
                if (key.startsWith(headerPrefix)) {
                    String header = key.substring(headerPrefix.length());
                    config.get(key).ifPresent(value -> header(header, value));
                }
            }
            return this;
        }

        /**
         * Spreads calls over {@code urls}, round-robin, skipping one that refused, timed out or
         * answered 502-504 for {@code marlin.discovery.eject-for} (30s).
         */
        public Builder urls(String service, List<String> urls) {
            this.instances = Instances.fixed(service, Instances.urls(urls, "the client's urls"), Instances.EJECT_FOR);
            this.base = null;
            return this;
        }

        /** Calls the instances {@code resolver} gives for {@code service}, asked again every 30s. */
        public Builder service(String service, ServiceResolver resolver) {
            this.instances = new Instances(service, resolver, Instances.REFRESH, Instances.EJECT_FOR, System::nanoTime);
            this.base = null;
            return this;
        }

        /** The name used in errors and in {@link HttpCallException#client()}. */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /** Where relative paths go, such as {@code https://api.github.com} or {@code http://orders:8080/v1}. */
        public Builder baseUrl(String url) {
            return baseUrl(url, "the base URL");
        }

        private Builder baseUrl(String url, String what) {
            URI uri;
            try {
                uri = URI.create(url.strip());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(what + " isn't a URL: use one such as https://api.example.com, not " + url + ".", e);
            }
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null) {
                throw new IllegalStateException(what + " must start with http:// or https:// and name a host, such as"
                    + " https://api.example.com, not " + url + ".");
            }
            if (uri.getRawQuery() != null) {
                throw new IllegalStateException(what + " can't have a query string (" + url + "). Add parameters to each call"
                    + " with .query(name, value), or to every call with an interceptor.");
            }
            this.base = uri;
            this.instances = null;
            return this;
        }

        /** A header sent with every call. */
        public Builder header(String name, String value) {
            headers.put(name, List.of(value));
            return this;
        }

        /** Sends {@code Authorization: Bearer <token>}. */
        public Builder bearer(String token) {
            String value = "Bearer " + token;
            authorization = () -> value;
            return this;
        }

        /** Sends {@code Authorization: Bearer <token>} with a token read before each attempt, for tokens that expire. */
        public Builder bearer(Supplier<String> token) {
            authorization = () -> "Bearer " + token.get();
            return this;
        }

        /** Sends Basic credentials. */
        public Builder basic(String username, String password) {
            String value = "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
            authorization = () -> value;
            return this;
        }

        /** How long a call waits for its answer, per attempt. 10 seconds by default. */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /** How long connecting may take. 5 seconds by default. */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /** Retries for calls that are safe to repeat. {@code Retry.of(2)} by default. */
        public Builder retry(Retry retry) {
            this.retry = retry;
            return this;
        }

        /** The largest answer read into memory, 10 MB by default. Use {@link Call#stream()} for larger ones. */
        public Builder maxBody(long bytes) {
            this.maxBody = bytes;
            return this;
        }

        /**
         * Sends the current request's {@code Authorization} header along when the client has no
         * credentials of its own. Off by default: only turn it on for services you run.
         */
        public Builder forwardAuthorization(boolean forward) {
            this.forwardAuthorization = forward;
            return this;
        }

        /** Sends the current request's {@code X-Request-Id} along. On by default. */
        public Builder forwardRequestId(boolean forward) {
            this.forwardRequestId = forward;
            return this;
        }

        /** Adds an interceptor; they run in the order added. */
        public Builder intercept(Interceptor interceptor) {
            interceptors.add(interceptor);
            return this;
        }

        /** The HTTP version. By default HTTP/2 for https:// (falling back to 1.1) and HTTP/1.1 for http://. */
        public Builder version(java.net.http.HttpClient.Version version) {
            this.version = version;
            return this;
        }

        /** TLS settings, such as a client certificate for mTLS or a private CA. */
        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        public Http build() {
            return new Http(this);
        }

        private static String env(String key) {
            return key.toUpperCase(java.util.Locale.ROOT).replace('.', '_').replace('-', '_');
        }
    }
}
