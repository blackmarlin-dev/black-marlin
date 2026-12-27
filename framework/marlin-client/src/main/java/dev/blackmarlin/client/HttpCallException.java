package dev.blackmarlin.client;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A call to another service that didn't succeed. Catch a subtype to handle one kind of failure:
 * {@link Status} (the service answered with an error status), {@link Timeout}, {@link Unreachable}
 * (no answer: connection refused, DNS, TLS) or {@link BadBody} (the answer didn't decode).
 *
 * <p>Left uncaught in a route, it answers 502 Bad Gateway, or 504 Gateway Timeout for a timeout.
 * The caller is told which service failed, not what it said; the full message goes to the log.
 */
public abstract sealed class HttpCallException extends HttpStatusException
    permits HttpCallException.Status, HttpCallException.Timeout, HttpCallException.Unreachable, HttpCallException.BadBody {

    private final String method;
    private final String target;
    private final String client;

    HttpCallException(int answer, String method, String target, String client, String message, Throwable cause) {
        super(answer, message, cause);
        this.method = method;
        this.target = target;
        this.client = client;
    }

    /** The HTTP method of the call. */
    public String method() {
        return method;
    }

    /** The URL called, without its query string. */
    public String target() {
        return target;
    }

    /** The client's name, such as {@code github}, or null for an {@link Http} built without one. */
    public String client() {
        return client;
    }

    @Override
    public String detail() {
        String who = client == null ? "A service this API depends on" : "The " + client + " service this API depends on";
        return this instanceof Timeout ? who + " didn't answer in time. Try again later."
            : who + " failed. Try again later.";
    }

    static String settings(String client) {
        return client == null ? "the Http builder" : "marlin.clients." + client;
    }

    /** The service answered with a status outside 2xx. */
    public static final class Status extends HttpCallException {

        private final int status;
        private final Map<String, List<String>> headers;
        private final byte[] body;

        Status(String method, String target, String client, int status, Map<String, List<String>> headers, byte[] body) {
            super(502, method, target, client, message(method, target, client, status, body), null);
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        private static String message(String method, String target, String client, int status, byte[] body) {
            String text = new String(body, 0, Math.min(body.length, 500), StandardCharsets.UTF_8).strip().replaceAll("\\s+", " ");
            String hint = switch (status) {
                case 401, 403 -> " Check the credentials in " + settings(client) + " (token, username and password, or headers).";
                case 404 -> " Check the path and the values in it.";
                case 429 -> " The service is limiting calls: make fewer, or catch HttpCallException.Status and use retryAfter().";
                default -> status >= 500 ? " The service failed; Black Marlin retries calls that are safe to repeat ("
                    + (client == null ? "retry(...) on the Http builder" : settings(client) + ".retries") + ")."
                    : " The service rejected the request: see what it said.";
            };
            return method + " " + target + " answered " + status + (text.isEmpty() ? "." : ": " + text + (body.length > 500 ? "…" : "") + ".") + hint;
        }

        /** The status the service answered. The route answers 502: see {@link #responseStatus()}. */
        @Override
        public int status() {
            return status;
        }

        public boolean isNotFound() {
            return status == 404;
        }

        public boolean isClientError() {
            return status >= 400 && status < 500;
        }

        public boolean isServerError() {
            return status >= 500;
        }

        /** The first value of a response header. */
        public Optional<String> header(String name) {
            return Response.first(headers, name);
        }

        /** The response body as text. */
        public String body() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /** The response body decoded from JSON, such as an error object the service documents. */
        public <T> T body(Class<T> type) {
            return Json.read(body, type);
        }

        /** The RFC 9457 problem document, when the service sent {@code application/problem+json}. */
        @SuppressWarnings("unchecked")
        public Optional<Map<String, Object>> problem() {
            boolean problem = header("Content-Type").map(t -> t.startsWith("application/problem+json")).orElse(false);
            if (!problem || body.length == 0) {
                return Optional.empty();
            }
            try {
                return Json.parse(body()) instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
            } catch (RuntimeException e) {
                return Optional.empty();
            }
        }

        /** How long the service asked callers to wait, from {@code Retry-After}. */
        public Optional<Duration> retryAfter() {
            return Response.retryAfter(headers);
        }
    }

    /** No answer came within the timeout. */
    public static final class Timeout extends HttpCallException {

        Timeout(String method, String target, String client, Duration timeout, boolean connecting, Throwable cause) {
            super(504, method, target, client, method + " " + target + (connecting
                ? " couldn't connect within " + Http.show(timeout) + ". Check that the service is up, or raise "
                    + settings(client) + (client == null ? " connectTimeout." : ".connect-timeout.")
                : " didn't answer within " + Http.show(timeout) + ". Raise " + settings(client)
                    + (client == null ? " timeout" : ".timeout") + ", or call .timeout(...) on this call, if the service is slow."), cause);
        }
    }

    /** The call got no answer: the connection was refused or reset, the host is unknown, or TLS failed. */
    public static final class Unreachable extends HttpCallException {

        Unreachable(String method, String target, String client, Throwable cause) {
            super(502, method, target, client, method + " " + target + " failed: " + reason(cause) + ". Check "
                + (client == null ? "the URL" : "marlin.clients." + client + ".url") + " and that the service is running.", cause);
        }

        private static String reason(Throwable cause) {
            String text = cause.getMessage();
            if (cause instanceof java.net.ConnectException && (text == null || text.isBlank())) {
                return "connection refused";
            }
            if (cause instanceof java.nio.channels.UnresolvedAddressException) {
                return "unknown host";
            }
            return text == null || text.isBlank() ? cause.getClass().getSimpleName() : text;
        }
    }

    /** The answer came but its body couldn't be read as the type asked for, or was too large. */
    public static final class BadBody extends HttpCallException {

        BadBody(String method, String target, String client, String problem, Throwable cause) {
            super(502, method, target, client, method + " " + target + " " + problem, cause);
        }
    }
}
