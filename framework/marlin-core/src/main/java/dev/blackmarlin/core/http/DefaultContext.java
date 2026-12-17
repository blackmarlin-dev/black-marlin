package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.JsonException;
import dev.blackmarlin.core.spi.Exchange;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

final class DefaultContext implements Context {

    static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final Pattern VALID_REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private final Exchange exchange;
    private final Config config;
    private final HttpMethod method;
    private final String path;
    private Map<String, String> pathParams = Map.of();
    private Map<String, String> query;
    private byte[] requestBody;

    private int status = 200;
    private final Map<String, String> responseHeaders = new LinkedHashMap<>();
    private byte[] responseBody = new byte[0];
    private boolean responded;
    private final Map<String, Object> attributes = new HashMap<>();
    private String requestId;
    /** The value last sent with {@link #json}, which interceptors see. */
    private Object jsonValue;
    /** The detail of the problem response sent for this request, for the request log. */
    String problemDetail;

    DefaultContext(Exchange exchange, Config config) {
        this.exchange = exchange;
        this.config = config;
        this.method = HttpMethod.parse(exchange.method());
        this.path = URLDecoder.decode(Route.normalize(exchange.rawPath()).replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    void pathParams(Map<String, String> params) {
        this.pathParams = Map.copyOf(params);
    }

    /** The status {@link #commit()} sends: a 200 with nothing sent becomes 204. */
    int finalStatus() {
        return !responded && status == 200 ? 204 : status;
    }

    /** Sends the buffered response to the engine. */
    void commit() throws IOException {
        status = finalStatus();
        responseHeaders.putIfAbsent(REQUEST_ID_HEADER, requestId());
        byte[] body = method == HttpMethod.HEAD || status == 204 || status == 304 ? new byte[0] : responseBody;
        exchange.respond(status, responseHeaders, body);
    }

    /** The method exactly as the client sent it, including ones {@link #method()} doesn't know. */
    String rawMethod() {
        return exchange.method();
    }

    String rawQuery() {
        return exchange.rawQuery();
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

    void reset() {
        jsonValue = null;
        problemDetail = null;
        responseHeaders.clear();
        responseBody = new byte[0];
        responded = false;
        status = 200;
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

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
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
    public String remoteAddress() {
        return exchange.remoteAddress();
    }

    @Override
    public String requestId() {
        if (requestId == null) {
            String sent = header(REQUEST_ID_HEADER).orElse("");
            requestId = VALID_REQUEST_ID.matcher(sent).matches() ? sent
                : String.format("%08x", ThreadLocalRandom.current().nextInt());
        }
        return requestId;
    }

    @Override
    public byte[] bodyBytes() {
        if (requestBody == null) {
            try {
                requestBody = exchange.body();
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read the request body", e);
            }
        }
        return requestBody;
    }

    @Override
    public String bodyText() {
        return new String(bodyBytes(), StandardCharsets.UTF_8);
    }

    @Override
    public <T> T body(Class<T> type) {
        String text = bodyText();
        if (text.isBlank()) {
            throw HttpStatusException.badRequest("A JSON request body is required");
        }
        try {
            return Json.read(text, type);
        } catch (JsonException e) {
            throw HttpStatusException.badRequest("Invalid request body: " + e.getMessage());
        }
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
    public Context header(String name, String value) {
        responseHeaders.put(name, value);
        return this;
    }

    @Override
    public void json(Object value) {
        bytes(Json.write(value).getBytes(StandardCharsets.UTF_8), "application/json");
        jsonValue = value;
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
        responseHeaders.putIfAbsent("Content-Type", contentType);
        responseBody = body;
        responded = true;
        jsonValue = null;
    }

    @Override
    public void noContent() {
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
