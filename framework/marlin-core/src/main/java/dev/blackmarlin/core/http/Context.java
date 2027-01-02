package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.util.Map;
import java.util.List;
import java.util.Optional;

/** The current request and its response. One per request. */
public interface Context {

    /**
     * Request attribute holding the signed-in caller's id, set by a route's access check from the
     * {@code Authenticator} that recognised the caller. Idempotency keys are scoped by it, so one caller can't replay another
     * caller's response.
     */
    String SUBJECT = "marlin.subject";

    /**
     * Attribute that, set to {@code true}, logs this request at DEBUG instead of INFO. Health
     * routes set it, so load balancer probes don't fill the log.
     */
    String QUIET = "marlin.quiet";

    /** The context of the request running on this thread. */
    static Context current() {
        return RequestScope.current();
    }

    // ------------------------------------------------------------ request

    /** The request method, or {@code null} for a method Black Marlin doesn't route. */
    HttpMethod method();

    /** Decoded request path without the query string. */
    String path();

    Map<String, String> pathParams();

    /** A path parameter as a string. Fails with 500 if the route has no such parameter. */
    String pathParam(String name);

    /** A path parameter converted to a type; a bad value fails with 400 naming the parameter. */
    <T> T pathParam(String name, Class<T> type);

    Optional<String> query(String name);

    /** A query parameter converted to a type, or {@code null} when absent. */
    <T> T query(String name, Class<T> type);

    Optional<String> header(String name);

    /**
     * Every value of a request header, in the order sent, such as several {@code Accept} lines.
     *
     * @param name header name, matched case-insensitively
     * @return its values; empty when absent
     */
    List<String> headers(String name);

    /** The names of the request's headers, each once, as a gateway passes them on. */
    List<String> headerNames();

    /**
     * The path exactly as the client sent it, still percent-encoded, for passing it on unchanged.
     * {@link #path()} is the decoded one routes match.
     *
     * @return the raw path
     * @throws HttpStatusException 400 when Marlin refused the path, such as one with a {@code ..}
     *                             segment or an encoded slash, as routing would answer
     */
    String rawPath();

    /** The query string as the client sent it, without the {@code ?}, or {@code null} when none. */
    String rawQuery();

    /**
     * A request header converted to {@code type}, as {@code @Header} parameters bind it. A missing
     * header is {@code null}, or a 400 response for a primitive type.
     *
     * @param <T>  the parameter type
     * @param name header name, matched case-insensitively
     * @param type String, UUID, a number, boolean or an enum
     * @return the converted value, or {@code null}
     */
    <T> T header(String name, Class<T> type);

    /**
     * A request cookie's value, from the {@code Cookie} header.
     *
     * @param name the cookie name, matched exactly
     * @return the value, or empty when the request doesn't carry it
     */
    Optional<String> cookie(String name);

    /**
     * The address of the peer that opened the connection: the client, or a proxy in front of
     * the app.
     *
     * @return the IP address, or an empty string when the engine doesn't know it
     */
    String remoteAddress();

    /**
     * The client's address. It's {@link #remoteAddress()} unless that's one of
     * {@code marlin.server.trusted-proxies}; then it's the right-most {@code X-Forwarded-For}
     * address that isn't a trusted proxy. Without trusted proxies the header is ignored, since
     * any caller can send it.
     *
     * @return the client's IP address
     */
    String clientAddress();

    /**
     * An id for this request, for matching log lines to it. It's the incoming {@code X-Request-Id}
     * header when that's a plausible id (up to 64 letters, digits, {@code . _ : -}), otherwise a
     * new random one. The response always carries it back as {@code X-Request-Id}.
     *
     * @return the request id, never {@code null}
     */
    String requestId();

    /**
     * This request's place in a W3C trace (ADR 0076): a valid incoming {@code traceparent}
     * continued, with a new span for this hop, or a trace this request started. marlin-client,
     * Kafka, gRPC and the queue send it on.
     *
     * @return the context, or {@code null} with {@code marlin.tracing.enabled: false}
     */
    dev.blackmarlin.core.tracing.TraceContext trace();

    /** The trace id: 32 hex characters shared by every hop of one action, or {@code null} with tracing off. */
    default String traceId() {
        var trace = trace();
        return trace == null ? null : trace.traceId();
    }

    /** This hop's span id: 16 hex characters, or {@code null} with tracing off. */
    default String spanId() {
        var trace = trace();
        return trace == null ? null : trace.spanId();
    }

    /**
     * The whole request body. A body over {@code marlin.server.max-body-size} (10MB by default)
     * fails with 413.
     */
    byte[] bodyBytes();

    /**
     * The request body as a stream, for bodies too large to hold in memory. Read it once; the same
     * size limit as {@link #bodyBytes()} applies while reading.
     *
     * @return the body; closing it is optional
     */
    java.io.InputStream bodyStream();

    /**
     * The request body as a stream with its own size limit, for routes that accept more than
     * {@code marlin.server.max-body-size}. Past {@code limit} bytes the request is refused with
     * 413, naming {@code setting} as the way to raise it.
     *
     * @param limit   the most bytes accepted
     * @param setting the config key that sets {@code limit}, named in the 413
     * @return the body; read it once
     */
    java.io.InputStream bodyStream(long limit, String setting);

    String bodyText();

    /**
     * The submitted form: {@code multipart/form-data} with files, or
     * {@code application/x-www-form-urlencoded}. Other content types fail with 415. Files go to
     * temporary storage that's cleared when the request ends; {@code marlin.uploads.*} sets the
     * limits. {@code @Form} records read this for you.
     *
     * @return the form's fields and files
     */
    default FormData form() {
        return form(FormSpec.ANY);
    }

    /**
     * The submitted form, taking files only in the fields {@code spec} names, with its limits.
     *
     * @param spec which fields take files, and how large
     * @return the form's fields and files
     */
    FormData form(FormSpec spec);

    /** The JSON body as a type. A missing or invalid body fails with 400. */
    <T> T body(Class<T> type);

    /**
     * The JSON body as a generic type, such as {@code List<Line>}. A missing or invalid body fails
     * with 400.
     */
    <T> T body(tools.jackson.core.type.TypeReference<T> type);

    // ------------------------------------------------------------ response

    Context status(int status);

    int statusCode();

    /** Sets a response header, replacing any value it had. For cookies use {@link #cookie(Cookie)}. */
    Context header(String name, String value);

    /**
     * Sends this response uncompressed, even when {@code marlin.server.compression.enabled} is on:
     * for a body that holds a secret beside text the caller sent. {@code @NoCompression} on a
     * route does the same.
     */
    Context noCompression();

    /**
     * A response header set so far.
     *
     * @param name the header name, matched case-insensitively
     * @return its value, or empty when not set
     */
    Optional<String> responseHeader(String name);

    /** Sets a cookie on the response. A cookie set twice in one response is sent once, as last set. */
    Context cookie(Cookie cookie);

    /**
     * Adds a {@code Set-Cookie} line exactly as given, as a gateway passes on one from the service
     * behind it. Build the app's own cookies with {@link #cookie(Cookie)}, which checks them.
     *
     * @param setCookie the header's value, such as {@code id=abc; Path=/; HttpOnly}
     * @return this context
     */
    Context setCookieHeader(String setCookie);

    /** Sends a value as JSON. */
    void json(Object value);

    /** Sends plain text. */
    void text(String text);

    /** Same as {@link #text(String)}, for Express-style familiarity. */
    default void send(String text) {
        text(text);
    }

    void html(String html);

    void bytes(byte[] body, String contentType);

    /**
     * Sends a body as a stream, such as a file, answering {@code Range} and conditional requests
     * when the download supports them. Returning a {@link Download} from a route does the same.
     *
     * @param download the body and its headers
     */
    void download(Download download);

    /**
     * Answers with a server-sent events stream (ADR 0064): {@code text/event-stream}, never
     * compressed, open until the client goes away or the stream closes. {@code handler} runs once
     * the headers are sent, with this request still current. Routes usually take an
     * {@link EventStream} parameter instead, which calls this.
     *
     * @param handler the work done with the stream
     */
    void events(EventStream.Handler handler);

    /**
     * Answers with a page rendered from a template by the app's
     * {@link dev.blackmarlin.core.spi.ViewRenderer}. A route that returns a {@link View} does this.
     *
     * @param view the template and its model
     */
    void render(View view);

    /** Sends 204 No Content. */
    void noContent();

    /**
     * Sends the client to {@code location} with a 302. Only pass addresses the app chose or
     * checked against a list, so the route can't send users to any site.
     */
    default void redirect(String location) {
        status(302).header("Location", location).header("Cache-Control", "no-store");
        bytes(new byte[0], "text/plain; charset=utf-8");
    }

    /**
     * Sends {@code response}: its status, headers and cookies, then its body as JSON, or no body
     * when it has none. A route that returns a {@link Response} does this.
     *
     * @param response the response to send
     */
    default void respond(Response<?> response) {
        if (response == null) {
            throw new IllegalStateException("A null Response can't be sent. Return Response.noContent() for an answer"
                + " without a body.");
        }
        status(response.status());
        response.headers().forEach(header -> header(header.getKey(), header.getValue()));
        response.cookies().forEach(this::cookie);
        if (response.status() == 204) {
            noContent();
        } else if (response.body() == null) {
            bytes(new byte[0], "text/plain; charset=utf-8");
        } else {
            json(response.body());
        }
    }

    /**
     * Sends {@code response} for the route {@code route}, as {@link #respond(Response)} does. In the
     * dev and test profiles, a status the route's {@code @Status} doesn't list is logged once, with
     * the fix, so the contract and the code don't drift (ADR 0075). Generated routes call this.
     *
     * @param response the response to send
     * @param route    the route's method, such as {@code BookmarksController.importAll}
     * @param listed   the statuses its {@code @Status} lists
     */
    default void respond(Response<?> response, String route, int... listed) {
        respond(response);
        ResponseStatuses.check(this, response.status(), route, listed);
    }

    boolean responded();

    // ------------------------------------------------------------ request-scoped data

    <T> T attribute(String name);

    Context attribute(String name, Object value);

    Config config();
}
