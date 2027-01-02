package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.JsonException;
import dev.blackmarlin.core.spi.Exchange;
import dev.blackmarlin.core.spi.ResponseHeaders;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

final class DefaultContext implements Context {

    static final String REQUEST_ID_HEADER = "X-Request-Id";
    static final String MAX_BODY_SIZE = "marlin.server.max-body-size";
    static final String MAX_UPLOAD_SIZE = "marlin.uploads.max-request-size";
    static final long DEFAULT_MAX_BODY_SIZE = 10L << 20;
    private static final long[] UNSATISFIABLE = new long[0];
    private static final Pattern VALID_REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private final Exchange exchange;
    private final Config config;
    private final TrustedProxies proxies;
    private String clientAddress;
    /**
     * Whether routing has begun: from then on, each change to the response headers is remembered
     * so {@link #reset()} can put back the ones global middleware set (CORS, security headers).
     */
    private boolean baselineMarked;
    /**
     * The headers changed since routing began, oldest first: each name with its value before the
     * first change, or null if it had none. Null until a change: cheaper than copying every header
     * on each request when only an error needs them (ADR 0046).
     */
    private List<String[]> undo;
    private final HttpMethod method;
    private final String path;
    private Map<String, String> pathParams = Map.of();
    private Route route;
    private Map<String, String> query;
    private byte[] requestBody;
    private boolean bodyTaken;
    /** The Content-Length the body stream was opened with, or -1. */
    private long declaredLength = -1;
    private FormData form;
    private final List<java.nio.file.Path> temporary = new java.util.ArrayList<>();
    /** A streamed response body, from {@link #download}, sent by {@link #commit()}. */
    private BodyWriter streamWriter;
    private long streamLength;

    private int status = 200;
    private final Map<String, String> responseHeaders = new LinkedHashMap<>();
    private final Map<String, Cookie> cookies = new LinkedHashMap<>();
    /** Set-Cookie lines passed on as they are, by a gateway. */
    private List<String> cookieLines = List.of();
    private byte[] responseBody = new byte[0];
    private boolean responded;
    private final Map<String, Object> attributes = new HashMap<>();
    private String requestId;
    /** Whether requests carry trace context ({@code marlin.tracing.enabled}), set by the pipeline. */
    boolean tracing = true;
    /** Whether the response carries {@code traceresponse}, set by the pipeline. */
    boolean traceResponse;
    private dev.blackmarlin.core.tracing.TraceContext trace;
    /** The value last sent with {@link #json}, which interceptors see. */
    private Object jsonValue;
    /** The detail of the problem response sent for this request, for the request log. */
    String problemDetail;
    /** The app's template engine and view globals; set by the pipeline. */
    Views views = Views.NONE;

    /** Ends bodies that stop arriving; set by the pipeline. */
    ReadWatch readWatch = ReadWatch.NONE;

    /** Gzips the buffered body when it should; set by the pipeline. */
    Compression compression = Compression.OFF;
    /** Whether JSON answers to GET get ETags ({@link ETags}); the pipeline sets it from the config. */
    boolean etags = true;
    // A value a module offered with its version, and the ETag json() took from it.
    private Object offeredValue;
    private String offeredVersion;
    private String versionedEtag;

    /** Where event streams subscribe; set by the pipeline for every request. */
    EventChannels eventChannels;

    /** Set by {@link #noCompression()}. */
    private boolean noCompression;

    /** The body stream handed out, released from the read watch when the request ends. */
    private LimitedInputStream body;

    DefaultContext(Exchange exchange, Config config) {
        this(exchange, config, TrustedProxies.NONE);
    }

    DefaultContext(Exchange exchange, Config config, TrustedProxies proxies) {
        this.exchange = exchange;
        this.config = config;
        this.proxies = proxies;
        this.method = HttpMethod.parse(exchange.method());
        String decoded;
        String refused = null;
        try {
            decoded = PathDecoder.decode(exchange.rawPath());
        } catch (PathDecoder.BadPath e) {
            // Kept printable for logs and error pages; the pipeline answers 400 before routing.
            decoded = Route.normalize(exchange.rawPath()).replaceAll("[^\\x21-\\x7E/]", "?");
            refused = e.getMessage();
        }
        this.path = decoded;
        this.badPath = refused;
    }

    /** Why the path was refused, or null: the pipeline answers 400 with it instead of routing. */
    final String badPath;

    void pathParams(Map<String, String> params) {
        this.pathParams = Map.copyOf(params);
    }

    /** The status {@link #commit()} sends: a 200 with nothing sent becomes 204. */
    void route(Route route) {
        this.route = route;
    }

    /** The matched route, or null before routing or when none matched. */
    Route route() {
        return route;
    }

    int finalStatus() {
        return !responded && status == 200 ? 204 : status;
    }

    /** Sends the buffered response to the engine. */
    void commit() throws IOException {
        status = finalStatus();
        if (!responseHeaders.containsKey(REQUEST_ID_HEADER)) {
            putHeader(REQUEST_ID_HEADER, requestId());
        }
        if (traceResponse && tracing) {
            putHeader("traceresponse", trace().traceresponse());
        }
        boolean noBody = method == HttpMethod.HEAD || status == 204 || status == 304;
        byte[] body = noBody ? new byte[0] : responseBody;
        // The engine reads Marlin's own headers: nothing reads or changes them after this.
        List<String> setCookies = cookies.isEmpty() ? cookieLines : java.util.stream.Stream.concat(cookieLines.stream(),
            cookies.values().stream().map(Cookie::toHeader)).toList();
        if (streamWriter != null && !noBody) {
            exchange.respond(status, new ResponseHeaders(responseHeaders, setCookies), streamLength, streamWriter);
        } else {
            if (!noBody) {
                body = compression.apply(status, responseHeaders, body, exchange.header("Accept-Encoding"), !setCookies.isEmpty(), noCompression);
            }
            exchange.respond(status, new ResponseHeaders(responseHeaders, setCookies), body);
        }
    }

    /** The method exactly as the client sent it, including ones {@link #method()} doesn't know. */
    String rawMethod() {
        return exchange.method();
    }

    @Override
    public String rawQuery() {
        return exchange.rawQuery();
    }

    @Override
    public String rawPath() {
        if (badPath != null) {
            throw HttpStatusException.badRequest(badPath);
        }
        return exchange.rawPath();
    }

    Object jsonValue() {
        return jsonValue;
    }

    /** The buffered response headers, for idempotent replays. */
    Map<String, String> responseHeaders() {
        return responseHeaders;
    }

    byte[] responseBody() {
        return responseBody;
    }

    /** Remembers the headers global middleware set before routing, such as CORS and security headers. */
    void markBaseline() {
        baselineMarked = true;
        undo = null;
    }

    /** Sets a response header. */
    private void putHeader(String name, String value) {
        remember(name);
        responseHeaders.put(name, value);
    }

    /** Before a header changes after routing began: keeps its value before the first change, for {@link #reset()}. */
    private void remember(String name) {
        if (!baselineMarked) {
            return;
        }
        if (undo == null) {
            undo = new ArrayList<>(4);
        } else {
            for (String[] change : undo) {
                if (change[0].equals(name)) {
                    return;
                }
            }
        }
        undo.add(new String[] {name, responseHeaders.get(name)});
    }

    /** Removes the response headers named {@code name} in any case, except {@code keep}, remembering them. */
    private void removeHeaders(String name, String keep) {
        String found;
        do {
            found = null;
            for (String existing : responseHeaders.keySet()) {
                if (existing.equalsIgnoreCase(name) && !existing.equals(keep)) {
                    found = existing;
                    break;
                }
            }
            if (found != null) {
                remember(found);
                responseHeaders.remove(found);
            }
        } while (found != null);
    }

    /**
     * Clears the response for an error handler. Headers set before routing stay, so the error
     * keeps its CORS and security headers.
     */
    void reset() {
        jsonValue = null;
        versionedEtag = null;
        problemDetail = null;
        if (undo != null) {
            for (int i = undo.size() - 1; i >= 0; i--) {
                String[] change = undo.get(i);
                if (change[1] == null) {
                    responseHeaders.remove(change[0]);
                } else {
                    responseHeaders.put(change[0], change[1]);
                }
            }
            undo = null;
        }
        responseHeaders.remove("Content-Type");
        cookies.clear();
        responseBody = new byte[0];
        streamWriter = null;
        responded = false;
        status = 200;
    }

    /** Whether the response is a streamed {@link Download}, which can't be stored for replays. */
    boolean streamed() {
        return streamWriter != null;
    }

    @Override
    public HttpMethod method() {
        return method;
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public Map<String, String> pathParams() {
        return pathParams;
    }

    @Override
    public String pathParam(String name) {
        String value = pathParams.get(name);
        if (value == null) {
            throw new IllegalArgumentException("The route has no path parameter '" + name + "'. Parameters: "
                + pathParams.keySet());
        }
        return value;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T pathParam(String name, Class<T> type) {
        return (T) Values.convert(pathParam(name), type, "Path parameter '" + name + "'");
    }

    @Override
    public Optional<String> query(String name) {
        if (query == null) {
            query = parseQuery(exchange.rawQuery());
        }
        return Optional.ofNullable(query.get(name));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T query(String name, Class<T> type) {
        return (T) Values.convert(query(name).orElse(null), type, "Query parameter '" + name + "'");
    }

    /** {@code application/x-www-form-urlencoded} decoding; a malformed escape is the client's 400, not a 500. */
    static String formDecode(String text, String where) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw HttpStatusException.badRequest("The " + where + " has a malformed escape: '%' must be followed by two hex digits.");
        }
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = formDecode(eq < 0 ? pair : pair.substring(0, eq), "query string");
            String value = eq < 0 ? "" : formDecode(pair.substring(eq + 1), "query string");
            out.putIfAbsent(key, value);
        }
        return out;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T header(String name, Class<T> type) {
        return (T) Values.convert(header(name).orElse(null), type, "Header '" + name + "'");
    }

    @Override
    public Optional<String> header(String name) {
        List<String> values = exchange.header(name);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    @Override
    public List<String> headers(String name) {
        return List.copyOf(exchange.header(name));
    }

    @Override
    public List<String> headerNames() {
        return exchange.headerNames();
    }

    @Override
    public String remoteAddress() {
        return exchange.remoteAddress();
    }

    @Override
    public String clientAddress() {
        if (clientAddress == null) {
            clientAddress = proxies.clientAddress(remoteAddress(), exchange.header("X-Forwarded-For"));
        }
        return clientAddress;
    }

    /** {@code String.format("%08x", value)} without the formatter. */
    static String hex8(int value) {
        String hex = Integer.toHexString(value);
        return hex.length() == 8 ? hex : "0".repeat(8 - hex.length()) + hex;
    }

    @Override
    public dev.blackmarlin.core.tracing.TraceContext trace() {
        if (!tracing) {
            return null;
        }
        if (trace == null) {
            trace = dev.blackmarlin.core.tracing.TraceContext.continuedOrStarted(
                header(dev.blackmarlin.core.tracing.TraceContext.TRACEPARENT).orElse(null),
                header(dev.blackmarlin.core.tracing.TraceContext.TRACESTATE).orElse(null));
        }
        return trace;
    }

    @Override
    public String requestId() {
        if (requestId == null) {
            String sent = header(REQUEST_ID_HEADER).orElse("");
            requestId = VALID_REQUEST_ID.matcher(sent).matches() ? sent
                : hex8(ThreadLocalRandom.current().nextInt());
        }
        return requestId;
    }

    @Override
    public byte[] bodyBytes() {
        if (requestBody == null) {
            try (InputStream in = bodyStream()) {
                requestBody = readAll(in, declaredLength);
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read the request body", e);
            }
        }
        return requestBody;
    }

    /**
     * The whole stream, read into an array the size of the body: {@code declared} bytes when the
     * Content-Length gave it, growing from 1 KB when it didn't. {@code readAllBytes()} starts with
     * 16 KB whatever the body's size. Bytes past the declared length (a gzipped body unpacks to
     * more) are read too, so nothing is cut off.
     */
    static byte[] readAll(InputStream in, long declared) throws IOException {
        if (declared >= 0 && declared <= Integer.MAX_VALUE - 8) {
            byte[] bytes = in.readNBytes((int) declared);
            int next = bytes.length == declared ? in.read() : -1;
            if (next < 0) {
                return bytes;
            }
            byte[] rest = in.readAllBytes();
            byte[] all = new byte[bytes.length + 1 + rest.length];
            System.arraycopy(bytes, 0, all, 0, bytes.length);
            all[bytes.length] = (byte) next;
            System.arraycopy(rest, 0, all, bytes.length + 1, rest.length);
            return all;
        }
        byte[] buffer = new byte[1024];
        int length = 0;
        for (int read; (read = in.read(buffer, length, buffer.length - length)) >= 0; ) {
            length += read;
            if (length == buffer.length) {
                buffer = Arrays.copyOf(buffer, (int) Math.min(buffer.length * 2L, Integer.MAX_VALUE - 8));
            }
        }
        return length == buffer.length ? buffer : Arrays.copyOf(buffer, length);
    }

    /** A Content-Length: digits only, so {@code +3}, {@code 3, 5} or {@code -1} can't frame a body two ways. */
    static long contentLength(String declared) {
        String digits = declared.strip();
        if (digits.isEmpty() || digits.length() > 18 || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw HttpStatusException.badRequest("Content-Length must be a number of bytes, not '" + declared + "'");
        }
        return Long.parseLong(digits);
    }

    @Override
    public InputStream bodyStream() {
        return bodyStream(config.getSize(MAX_BODY_SIZE, DEFAULT_MAX_BODY_SIZE), MAX_BODY_SIZE);
    }

    @Override
    public InputStream bodyStream(long limit, String key) {
        if (requestBody != null) {
            return new ByteArrayInputStream(requestBody);
        }
        if (bodyTaken) {
            throw new IllegalStateException("The request body was already read as a stream. Read it once: keep the stream"
                + " ctx.bodyStream() returned, or call ctx.bodyBytes() each time instead.");
        }
        bodyTaken = true;
        Optional<String> declared = header("Content-Length");
        if (declared.isPresent()) {
            long size = contentLength(declared.get());
            if (size > limit) {
                throw LimitedInputStream.tooLarge(limit, key);
            }
            declaredLength = size;
        }
        try {
            // A gzipped body is unpacked before the limit counts it, so it can't expand past it.
            body = new LimitedInputStream(compression.requestBody(exchange.bodyStream(), header("Content-Encoding").orElse(null)),
                limit, key, readWatch);
            return body;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the request body", e);
        }
    }

    @Override
    public String bodyText() {
        return new String(bodyBytes(), StandardCharsets.UTF_8);
    }

    @Override
    public <T> T body(Class<T> type) {
        String text = jsonBodyText();
        try {
            return Json.read(text, type);
        } catch (JsonException e) {
            throw HttpStatusException.badRequest("Invalid request body: " + e.getMessage());
        }
    }

    @Override
    public <T> T body(tools.jackson.core.type.TypeReference<T> type) {
        String text = jsonBodyText();
        try {
            return Json.read(text, type);
        } catch (JsonException e) {
            throw HttpStatusException.badRequest("Invalid request body: " + e.getMessage());
        }
    }

    private String jsonBodyText() {
        // HTML forms can't send JSON content types, so this also stops forms on other sites posting
        // a JSON-shaped text/plain body with the user's cookies.
        Optional<String> contentType = header("Content-Type");
        if (contentType.isPresent() && !isJson(contentType.get())) {
            throw new HttpStatusException(415, "The body must be JSON: send it with Content-Type: application/json, not "
                + contentType.get().strip() + ".");
        }
        String text = bodyText();
        if (text.isBlank()) {
            throw HttpStatusException.badRequest("A JSON request body is required");
        }
        return text;
    }

    @Override
    public Context status(int status) {
        if (status < 100 || status > 599) {
            throw new IllegalArgumentException("Invalid HTTP status " + status);
        }
        this.status = status;
        return this;
    }

    @Override
    public int statusCode() {
        return status;
    }

    @Override
    public Context noCompression() {
        noCompression = true;
        return this;
    }

    @Override
    public Context header(String name, String value) {
        if (name.equalsIgnoreCase("Set-Cookie")) {
            throw new IllegalArgumentException("Set cookies with ctx.cookie(Cookie.of(name, value)), so several can be sent.");
        }
        removeHeaders(name, name);
        putHeader(name, value);
        return this;
    }

    @Override
    public FormData form(FormSpec spec) {
        if (form != null) {
            return form;
        }
        String contentType = header("Content-Type").orElse("");
        String media = MediaTypes.essence(contentType);
        if (media.equals("multipart/form-data")) {
            Multipart.Limits limits = Multipart.Limits.from(config);
            // Files declared with @MaxSize raise the request limit to fit them, plus room for fields.
            long configured = config.getSize(MAX_UPLOAD_SIZE, 50L << 20);
            long requestLimit = spec.declaredBytes() > 0 ? Math.max(configured, spec.declaredBytes() + (1L << 20)) : configured;
            form = Multipart.parse(bodyStream(requestLimit, MAX_UPLOAD_SIZE), Multipart.boundary(contentType), spec, limits, temporary);
        } else if (media.equals("application/x-www-form-urlencoded")) {
            form = urlEncoded(bodyText());
        } else if (media.isEmpty() && bodyBytes().length == 0) {
            form = FormData.empty();
        } else {
            throw new HttpStatusException(415, "Send the form as multipart/form-data (with files) or"
                + " application/x-www-form-urlencoded, not " + (media.isEmpty() ? "without a Content-Type" : contentType.strip()) + ".");
        }
        return form;
    }

    private static FormData urlEncoded(String body) {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                fields.computeIfAbsent(formDecode(name, "form"), k -> new java.util.ArrayList<>())
                    .add(formDecode(value, "form"));
            } catch (IllegalArgumentException e) {
                throw HttpStatusException.badRequest("The form has a badly encoded field: '" + pair + "'");
            }
        }
        return new FormData(fields, new LinkedHashMap<>());
    }

    /** Deletes the request's temporary upload files. Called once the response is sent. */
    void cleanup() {
        if (body != null) {
            body.release();
        }
        for (java.nio.file.Path file : temporary) {
            try {
                java.nio.file.Files.deleteIfExists(file);
            } catch (IOException e) {
                System.getLogger(DefaultContext.class.getName()).log(System.Logger.Level.WARNING,
                    "Cannot delete the temporary upload " + file, e);
            }
        }
        temporary.clear();
    }

    private static boolean isJson(String contentType) {
        String media = contentType.split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT);
        return media.equals("application/json") || (media.startsWith("application/") && media.endsWith("+json"));
    }

    @Override
    public Optional<String> responseHeader(String name) {
        return responseHeaders.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
            .map(Map.Entry::getValue).findFirst();
    }

    @Override
    public Context cookie(Cookie cookie) {
        cookies.remove(cookie.name());
        cookies.put(cookie.name(), cookie);
        return this;
    }

    @Override
    public Context setCookieHeader(String setCookie) {
        if (setCookie.indexOf('\r') >= 0 || setCookie.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("A Set-Cookie header can't hold a line break; pass one cookie's line at a time.");
        }
        if (cookieLines.isEmpty()) {
            cookieLines = new ArrayList<>(2);
        }
        cookieLines.add(setCookie);
        return this;
    }

    @Override
    public Optional<String> cookie(String name) {
        return cookie(exchange.header("Cookie"), name);
    }

    /** A cookie's value from the {@code Cookie} headers; quotes around it are dropped. */
    static Optional<String> cookie(List<String> headers, String name) {
        for (String header : headers) {
            for (String pair : header.split(";")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && pair.substring(0, eq).strip().equals(name)) {
                    String value = pair.substring(eq + 1).strip();
                    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                        value = value.substring(1, value.length() - 1);
                    }
                    return Optional.of(value);
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public void json(Object value) {
        // Exactly the value a module offered with its version, such as a @Cached entry: the version
        // is the ETag, so a client that has it gets a 304 without the value being written.
        String versioned = value != null && value == offeredValue && etagsApply() ? ETags.ofVersion(offeredVersion) : null;
        if (versioned != null && clientHas(versioned)) {
            bytes(new byte[0], "application/json");
            header("ETag", versioned);
            status = 304;
            jsonValue = value;
            return;
        }
        bytes(Json.writeOutgoingBytes(value), "application/json");
        jsonValue = value;
        versionedEtag = versioned;
    }

    void offerVersion(Object value, String version) {
        offeredValue = value;
        offeredVersion = version;
    }

    private boolean etagsApply() {
        return etags && (method == HttpMethod.GET || method == HttpMethod.HEAD) && status == 200;
    }

    private boolean clientHas(String etag) {
        return header("If-None-Match").filter(listed -> ETags.listed(listed, etag)).isPresent();
    }

    /**
     * Gives a JSON answer to GET its ETag, unless the handler set one, and turns it into a 304
     * when the request's If-None-Match lists it. The pipeline calls it once the route has answered.
     */
    void conditional() {
        if (!etagsApply() || !responded || streamWriter != null) {
            return;
        }
        String type = MediaTypes.essence(responseHeaders.getOrDefault("Content-Type", "").toLowerCase(java.util.Locale.ROOT));
        if (!type.equals("application/json") && !type.endsWith("+json")) {
            return;
        }
        String name = responseHeaders.keySet().stream().filter(n -> n.equalsIgnoreCase("ETag")).findFirst().orElse(null);
        String etag = name != null ? responseHeaders.get(name) : versionedEtag != null ? versionedEtag : ETags.of(responseBody);
        if (name == null) {
            putHeader("ETag", etag);
        }
        if (clientHas(etag)) {
            status = 304;
        }
    }

    @Override
    public void text(String text) {
        bytes(text.getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
    }

    @Override
    public void html(String html) {
        bytes(html.getBytes(StandardCharsets.UTF_8), "text/html; charset=utf-8");
    }

    @Override
    public void bytes(byte[] body, String contentType) {
        if (!responseHeaders.containsKey("Content-Type")) {
            putHeader("Content-Type", contentType);
        }
        responseBody = body;
        streamWriter = null;
        responded = true;
        jsonValue = null;
        versionedEtag = null;
    }

    @Override
    public void render(View view) {
        java.util.Objects.requireNonNull(view, "view");
        if (views.renderer() == null) {
            throw new IllegalStateException("A route answered with " + view + ", but the app has no template engine. Run"
                + " `marlin add template`, or provide one: @Provides static Templates templates(Config config) {"
                + " return Templates.fromConfig(config); } with marlin-template.");
        }
        Map<String, Object> model = new LinkedHashMap<>();
        for (dev.blackmarlin.core.spi.ViewGlobals globals : views.globals()) {
            model.putAll(globals.globals(this));
        }
        model.putAll(view.model());
        String html = views.renderer().render(view.template(), model);
        if (view.statusCode() > 0) {
            status(view.statusCode());
        }
        removeHeaders("Content-Type", null);
        html(html);
    }

    @Override
    public void download(Download download) {
        java.util.Objects.requireNonNull(download, "download");
        jsonValue = null;
        responseBody = new byte[0];
        streamWriter = null;
        responded = true;
        header("Content-Type", download.contentType());
        if (download.disposition() != null) {
            header("Content-Disposition", download.disposition());
        }
        if (download.cacheControl() != null) {
            header("Cache-Control", download.cacheControl());
        }
        if (download.etag() != null) {
            header("ETag", download.etag());
        }
        if (download.lastModified() != null) {
            header("Last-Modified", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                .format(download.lastModified().atZone(java.time.ZoneOffset.UTC)));
        }
        boolean read = method == HttpMethod.GET || method == HttpMethod.HEAD;
        if (read && status == 200 && notModified(download)) {
            status = 304;
            return;
        }
        long length = download.length();
        if (download.ranged()) {
            header("Accept-Ranges", "bytes");
            Optional<String> range = header("Range");
            if (method == HttpMethod.GET && status == 200 && range.isPresent() && ifRangeHolds(download)) {
                long[] span = range(range.get(), length);
                if (span == UNSATISFIABLE) {
                    status = 416;
                    header("Content-Range", "bytes */" + length);
                    return;
                }
                if (span != null) {
                    status = 206;
                    header("Content-Range", "bytes " + span[0] + "-" + span[1] + "/" + length);
                    streamLength = span[1] - span[0] + 1;
                    streamWriter = download.slice(span[0], streamLength);
                    return;
                }
            }
        }
        streamLength = length;
        streamWriter = download.whole();
    }

    @Override
    public void events(EventStream.Handler handler) {
        java.util.Objects.requireNonNull(handler, "handler");
        jsonValue = null;
        responseBody = new byte[0];
        streamWriter = null;
        responded = true;
        if (eventChannels.stopping()) {
            // The client's EventSource retries, and reaches an instance that isn't stopping.
            status = 503;
            header("Retry-After", "1");
            bytes("The app is shutting down; reconnect.".getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
            return;
        }
        header("Content-Type", "text/event-stream; charset=utf-8");
        header("Cache-Control", "no-cache");
        // Proxies such as nginx otherwise hold events back to fill a buffer.
        header("X-Accel-Buffering", "no");
        noCompression = true;
        java.time.Duration heartbeat = config.getDuration("marlin.server.events.heartbeat", java.time.Duration.ofSeconds(15));
        int buffer = config.getInt("marlin.server.events.buffer", 256);
        String name = route == null ? path : method + " " + route.path();
        DefaultEventStream stream = new DefaultEventStream(eventChannels, name, heartbeat, buffer, header("Last-Event-ID").orElse(null));
        streamLength = -1;
        streamWriter = out -> ScopedValue.where(RequestScope.CURRENT, this).run(() -> stream.run(out, handler));
    }

    private boolean notModified(Download download) {
        Optional<String> ifNoneMatch = header("If-None-Match");
        if (ifNoneMatch.isPresent()) {
            return download.etag() != null && ETags.listed(ifNoneMatch.get(), download.etag());
        }
        Optional<String> ifModifiedSince = header("If-Modified-Since");
        if (ifModifiedSince.isPresent() && download.lastModified() != null) {
            java.time.Instant since = httpDate(ifModifiedSince.get());
            return since != null && !download.lastModified().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).isAfter(since);
        }
        return false;
    }

    /** If-Range: send the range only if the client's copy is still current. */
    private boolean ifRangeHolds(Download download) {
        Optional<String> ifRange = header("If-Range");
        if (ifRange.isEmpty()) {
            return true;
        }
        String value = ifRange.get().strip();
        if (value.startsWith("\"") || value.startsWith("W/")) {
            // Strong comparison: a weak validator never matches.
            return download.etag() != null && !download.etag().startsWith("W/") && value.equals(download.etag());
        }
        java.time.Instant date = httpDate(value);
        return date != null && download.lastModified() != null
            && download.lastModified().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).equals(date);
    }

    private static java.time.Instant httpDate(String value) {
        try {
            return java.time.ZonedDateTime.parse(value.strip(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /**
     * The first and last byte a {@code Range} header asks for, {@code null} to ignore it (not
     * bytes, malformed, or several ranges), or {@link #UNSATISFIABLE}.
     */
    static long[] range(String header, long length) {
        String value = header.strip();
        if (!value.regionMatches(true, 0, "bytes=", 0, 6) || value.indexOf(',') >= 0) {
            return null;
        }
        String spec = value.substring(6).strip();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        try {
            String first = spec.substring(0, dash).strip();
            String last = spec.substring(dash + 1).strip();
            if (first.isEmpty()) {
                long suffix = Long.parseLong(last);
                if (suffix <= 0 || length == 0) {
                    return UNSATISFIABLE;
                }
                return new long[] {Math.max(0, length - suffix), length - 1};
            }
            long start = Long.parseLong(first);
            long end = last.isEmpty() ? Long.MAX_VALUE : Long.parseLong(last);
            if (start < 0 || end < start) {
                return null;
            }
            if (start >= length) {
                return UNSATISFIABLE;
            }
            return new long[] {start, Math.min(end, length - 1)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public void noContent() {
        streamWriter = null;
        jsonValue = null;
        status = 204;
        responseBody = new byte[0];
        responded = true;
    }

    @Override
    public boolean responded() {
        return responded;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T attribute(String name) {
        return (T) attributes.get(name);
    }

    @Override
    public Context attribute(String name, Object value) {
        attributes.put(name, value);
        return this;
    }

    @Override
    public Config config() {
        return config;
    }
}
