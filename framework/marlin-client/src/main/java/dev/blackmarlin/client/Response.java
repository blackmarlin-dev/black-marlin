package dev.blackmarlin.client;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.JsonException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import tools.jackson.core.type.TypeReference;

/**
 * An answer from another service: status, headers and body. Calls that end in
 * {@link Call#send()} get one; the body is read into memory unless the call asked for
 * {@link Call#stream()}.
 */
public final class Response implements AutoCloseable {

    private final int status;
    private final Map<String, List<String>> headers;
    private byte[] body;
    private InputStream stream;
    // Set by Http once the chain returns, for error messages.
    String method = "GET";
    String target = "";
    String client;

    private Response(int status, Map<String, List<String>> headers, byte[] body, InputStream stream) {
        this.status = status;
        Map<String, List<String>> copy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.forEach((name, values) -> {
            if (!name.startsWith(":")) {   // HTTP/2 pseudo-headers
                copy.put(name, List.copyOf(values));
            }
        });
        this.headers = Collections.unmodifiableMap(copy);
        this.body = body;
        this.stream = stream;
    }

    /** A response, for interceptors that answer without the network and for tests. */
    public static Response of(int status, Map<String, List<String>> headers, byte[] body) {
        return new Response(status, headers, body == null ? new byte[0] : body, null);
    }

    /** A JSON response with status 200, for interceptors and tests. */
    public static Response json(Object value) {
        return of(200, Map.of("Content-Type", List.of("application/json")), Json.writeBytes(value));
    }

    static Response streamed(int status, Map<String, List<String>> headers, InputStream stream) {
        return new Response(status, headers, null, stream);
    }

    public int status() {
        return status;
    }

    /** Whether the status is 2xx. */
    public boolean ok() {
        return status >= 200 && status < 300;
    }

    /** Every header, with case-insensitive names. */
    public Map<String, List<String>> headers() {
        return headers;
    }

    /** The first value of a header. */
    public Optional<String> header(String name) {
        return first(headers, name);
    }

    /** The body. Reads a streamed body to the end. */
    public byte[] bytes() {
        if (body == null) {
            try (InputStream in = stream) {
                body = in.readAllBytes();
            } catch (IOException e) {
                throw new HttpCallException.Unreachable(method, target, client, e);
            } finally {
                stream = null;
            }
        }
        return body;
    }

    /** The body as text, decoded with the charset of {@code Content-Type} (UTF-8 when none). */
    public String text() {
        String charset = header("Content-Type").flatMap(Response::charset).orElse("UTF-8");
        try {
            return new String(bytes(), charset);
        } catch (java.io.UnsupportedEncodingException e) {
            return new String(bytes(), StandardCharsets.UTF_8);
        }
    }

    /** The body decoded from JSON. */
    public <T> T json(Class<T> type) {
        try {
            return Json.read(bytes(), type);
        } catch (JsonException e) {
            throw badBody(type.getSimpleName(), e);
        }
    }

    /** The body decoded from JSON into a generic type, such as {@code new TypeReference<List<Repo>>() {}}. */
    public <T> T json(TypeReference<T> type) {
        try {
            return Json.read(bytes(), type);
        } catch (JsonException e) {
            throw badBody(type.getType().getTypeName().replaceAll("[a-z][a-z0-9_]*\\.", ""), e);
        }
    }

    private HttpCallException badBody(String type, JsonException e) {
        return new HttpCallException.BadBody(method, target, client, "answered " + status + ", but the body isn't "
            + article(type) + ": " + e.getMessage() + ". Check that the return type matches what the service sends.", e);
    }

    private static String article(String type) {
        return ("AEIOU".indexOf(Character.toUpperCase(type.charAt(0))) >= 0 ? "an " : "a ") + type;
    }

    /** The body as a stream. Close it, or this response, when done. */
    public InputStream stream() {
        if (stream != null) {
            InputStream out = stream;
            stream = null;
            return out;
        }
        return new ByteArrayInputStream(bytes());
    }

    /** Releases the connection of a streamed body that wasn't read. */
    @Override
    public void close() {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                stream = null;
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    static Optional<String> first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        if (values == null) {
            for (var e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    values = e.getValue();
                    break;
                }
            }
        }
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    static Optional<Duration> retryAfter(Map<String, List<String>> headers) {
        return first(headers, "Retry-After").flatMap(value -> {
            String v = value.strip();
            try {
                return Optional.of(Duration.ofSeconds(Math.max(0, Long.parseLong(v))));
            } catch (NumberFormatException notSeconds) {
                try {
                    Instant at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                    Duration wait = Duration.between(Instant.now(), at);
                    return Optional.of(wait.isNegative() ? Duration.ZERO : wait);
                } catch (RuntimeException notDate) {
                    return Optional.empty();
                }
            }
        });
    }

    private static Optional<String> charset(String contentType) {
        for (String part : contentType.split(";")) {
            String p = part.strip();
            if (p.regionMatches(true, 0, "charset=", 0, 8)) {
                return Optional.of(p.substring(8).replace("\"", "").strip());
            }
        }
        return Optional.empty();
    }
}
