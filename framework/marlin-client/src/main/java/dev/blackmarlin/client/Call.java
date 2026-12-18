package dev.blackmarlin.client;

import dev.blackmarlin.core.json.Json;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.type.TypeReference;

/**
 * One call being prepared: path values, query parameters, headers and a body, then a method that
 * sends it and reads the answer. Statuses outside 2xx are thrown as {@link HttpCallException.Status}.
 *
 * <pre>{@code
 * Repo repo = github.get("/repos/{owner}/{repo}", "octocat", "hello-world").json(Repo.class);
 * List<Issue> issues = github.get("/repos/{owner}/{repo}/issues", owner, repo)
 *     .query("state", "open")
 *     .json(new TypeReference<List<Issue>>() {});
 * }</pre>
 *
 * A call is used once, on one thread.
 */
public final class Call {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^/{}]+)}");

    private final Http http;
    private final String method;
    private final String path;
    private final Map<String, String> pathValues = new LinkedHashMap<>();
    private final List<String[]> query = new ArrayList<>();
    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private byte[] body;
    private Duration timeout;
    private Retry retry;

    Call(Http http, String method, String path, Object[] values) {
        this.http = http;
        this.method = method;
        this.path = path;
        Matcher m = PLACEHOLDER.matcher(path);
        int i = 0;
        while (m.find() && i < values.length) {
            path(m.group(1), values[i++]);
        }
        if (i < values.length) {
            throw new IllegalArgumentException(method + " " + path + " has " + i + " {placeholders} but got " + values.length
                + " values. Pass one value per placeholder, in order.");
        }
    }

    /** Fills the path placeholder {@code {name}}. The value is percent-encoded. */
    public Call path(String name, Object value) {
        if (value == null) {
            throw new IllegalArgumentException(method + " " + path + " got null for {" + name + "}. Pass a value: an empty"
                + " path segment would call a different URL.");
        }
        pathValues.put(name, String.valueOf(value));
        return this;
    }

    /**
     * Adds a query parameter. Null is left out; a collection or array adds the name once per item,
     * as in {@code ?tag=a&tag=b}.
     */
    public Call query(String name, Object value) {
        switch (value) {
            case null -> { }
            case Iterable<?> items -> items.forEach(item -> query(name, item));
            case Object[] items -> { for (Object item : items) query(name, item); }
            case Optional<?> optional -> optional.ifPresent(v -> query(name, v));
            default -> query.add(new String[] {name, String.valueOf(value)});
        }
        return this;
    }

    /** Sets a header for this call, over the client's own. Null is left out. */
    public Call header(String name, Object value) {
        if (value != null) {
            headers.put(name, List.of(String.valueOf(value)));
        }
        return this;
    }

    /** Sets {@code Accept}. */
    public Call accept(String mediaType) {
        return header("Accept", mediaType);
    }

    /**
     * Sets {@code Idempotency-Key}, telling the service that a repeat of this call is the same
     * call. Calls with one are retried like GET, POST included.
     */
    public Call idempotencyKey(String key) {
        return header("Idempotency-Key", key);
    }

    /** Sends {@code value} as JSON. */
    public Call body(Object value) {
        return body(Json.writeBytes(value), "application/json");
    }

    /** Sends text with the given content type, such as {@code text/csv}. */
    public Call body(String text, String contentType) {
        return body(text.getBytes(StandardCharsets.UTF_8), contentType.contains("charset") ? contentType : contentType + "; charset=utf-8");
    }

    /** Sends bytes with the given content type. */
    public Call body(byte[] bytes, String contentType) {
        this.body = bytes.clone();
        headers.putIfAbsent("Content-Type", List.of(contentType));
        return this;
    }

    /** Sends a form, {@code application/x-www-form-urlencoded}. Null values are left out. */
    public Call form(Map<String, ?> fields) {
        StringBuilder out = new StringBuilder();
        fields.forEach((name, value) -> {
            if (value != null) {
                out.append(out.isEmpty() ? "" : "&").append(Http.encode(name, true)).append('=').append(Http.encode(String.valueOf(value), true));
            }
        });
        return body(out.toString().getBytes(StandardCharsets.UTF_8), "application/x-www-form-urlencoded");
    }

    /** A timeout for this call alone. */
    public Call timeout(Duration timeout) {
        this.timeout = timeout;
        return this;
    }

    /** Retries for this call alone. */
    public Call retry(Retry retry) {
        this.retry = retry;
        return this;
    }

    // ---------------------------------------------------------------- sending

    /** Sends the call and returns the answer, read into memory. */
    public Response send() {
        Response response = http.execute(this, false);
        if (!response.ok()) {
            throw http.statusError(this, response);
        }
        return response;
    }

    /** Sends the call and decodes the JSON answer. */
    public <T> T json(Class<T> type) {
        return send().json(type);
    }

    /** Sends the call and decodes the JSON answer into a generic type. */
    public <T> T json(TypeReference<T> type) {
        return send().json(type);
    }

    /** Sends the call; a 404 answer is empty instead of an error. */
    public <T> Optional<T> optional(Class<T> type) {
        Response response = http.execute(this, false);
        return response.status() == 404 ? Optional.empty() : Optional.of(checked(response).json(type));
    }

    /** Sends the call; a 404 answer is empty instead of an error. */
    public <T> Optional<T> optional(TypeReference<T> type) {
        Response response = http.execute(this, false);
        return response.status() == 404 ? Optional.empty() : Optional.of(checked(response).json(type));
    }

    /** Sends the call and returns the answer as text. */
    public String text() {
        return send().text();
    }

    /** Sends the call and returns the answer's bytes. */
    public byte[] bytes() {
        return send().bytes();
    }

    /**
     * Sends the call and returns the answer as a stream, without reading it into memory, for large
     * downloads. Close the stream when done. The timeout covers the wait for the answer to begin.
     */
    public InputStream stream() {
        Response response = http.execute(this, true);
        if (!response.ok()) {
            throw http.statusError(this, response);
        }
        return response.stream();
    }

    private Response checked(Response response) {
        if (!response.ok()) {
            throw http.statusError(this, response);
        }
        return response;
    }

    // ---------------------------------------------------------------- for Http

    String method() {
        return method;
    }

    Map<String, List<String>> headers() {
        return headers;
    }

    byte[] body() {
        return body;
    }

    Duration timeout() {
        return timeout;
    }

    Retry retry() {
        return retry;
    }

    /** The path with its placeholders filled, then the query string. */
    String pathAndQuery() {
        Matcher m = PLACEHOLDER.matcher(path);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = pathValues.get(m.group(1));
            if (value == null) {
                throw new IllegalStateException(method + " " + path + " has no value for {" + m.group(1) + "}. Pass it to "
                    + method.toLowerCase() + "(...) or call .path(\"" + m.group(1) + "\", value).");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(Http.encode(value, false)));
        }
        m.appendTail(out);
        for (int i = 0; i < query.size(); i++) {
            String[] q = query.get(i);
            out.append(i == 0 && out.indexOf("?") < 0 ? '?' : '&').append(Http.encode(q[0], true)).append('=').append(Http.encode(q[1], true));
        }
        return out.toString();
    }

    URI uri() {
        return http.resolve(pathAndQuery());
    }
}
