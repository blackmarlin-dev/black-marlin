package dev.blackmarlin.core.http;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A response whose status or headers a route chooses as it runs, with a body of type
 * {@code T} (ADR 0075). Return one from a route, and list the statuses it can answer on
 * {@code @Status}:
 *
 * <pre>{@code
 * @Post("/imports")
 * @Status({200, 202})
 * public Response<ImportResult> importAll(@Body ImportRequest request) {
 *     if (request.bookmarks().size() <= 20) {
 *         return Response.ok(imports.now(request.bookmarks()));
 *     }
 *     return Response.accepted(imports.later(request.bookmarks()));
 * }
 * }</pre>
 *
 * <p>The body's type stays known, so OpenAPI and the TypeScript client describe it for every
 * listed status. Errors are still thrown ({@link HttpStatusException} or an exception with
 * {@code @ErrorStatus}), so they share the app's problem+json. A {@code Response} is immutable:
 * each wither returns a new one.
 *
 * @param <T> the body's type; {@link Void} when there's no body
 */
public final class Response<T> {

    private final int status;
    private final T body;
    private final List<Map.Entry<String, String>> headers;
    private final List<Cookie> cookies;

    private Response(int status, T body, List<Map.Entry<String, String>> headers, List<Cookie> cookies) {
        this.status = status;
        this.body = body;
        this.headers = headers;
        this.cookies = cookies;
    }

    /** 200 OK with {@code body}. */
    public static <T> Response<T> ok(T body) {
        return status(200, body);
    }

    /**
     * 201 Created with {@code body} and a {@code Location} header naming the new resource.
     *
     * @param body     the created resource
     * @param location where the client can read it, such as {@code /bookmarks/42}
     */
    public static <T> Response<T> created(T body, String location) {
        return status(201, body).location(location);
    }

    /** 201 Created with {@code body} and a {@code Location} header naming the new resource. */
    public static <T> Response<T> created(T body, URI location) {
        return created(body, location.toString());
    }

    /** 202 Accepted with {@code body}: the work was taken and will finish later. */
    public static <T> Response<T> accepted(T body) {
        return status(202, body);
    }

    /** 204 No Content. */
    public static Response<Void> noContent() {
        return new Response<>(204, null, List.of(), List.of());
    }

    /**
     * 302 Found: sends the client to {@code location}. Only pass addresses the app chose or
     * checked against a list, so the route can't send users to any site.
     */
    public static Response<Void> redirect(String location) {
        return new Response<Void>(302, null, List.of(), List.of()).location(location).cacheControl("no-store");
    }

    /**
     * 303 See Other: after a form post, sends the client to {@code location} with a GET.
     * The same care as {@link #redirect(String)} applies.
     */
    public static Response<Void> seeOther(String location) {
        return new Response<Void>(303, null, List.of(), List.of()).location(location).cacheControl("no-store");
    }

    /**
     * Any status with {@code body}. For errors, throw {@link HttpStatusException} instead, so the
     * client gets the app's problem+json.
     *
     * @param status the status code, from 100 to 599
     * @param body   the body, or null for none
     */
    public static <T> Response<T> status(int status, T body) {
        if (status < 100 || status > 599) {
            throw new IllegalArgumentException("Response.status(" + status + ", ...) isn't an HTTP status. Use a code from"
                + " 100 to 599, such as 200 or 202.");
        }
        if ((status == 204 || status == 304) && body != null) {
            throw new IllegalArgumentException("A " + status + " response has no body, but one was given. Use "
                + (status == 204 ? "Response.noContent()" : "Response.status(304, null)") + ", or another status for the body.");
        }
        return new Response<>(status, body, List.of(), List.of());
    }

    /**
     * Adds a response header. A header set twice is sent with the last value. For cookies use
     * {@link #cookie(Cookie)}.
     */
    public Response<T> header(String name, String value) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        if (name.equalsIgnoreCase("Set-Cookie")) {
            throw new IllegalArgumentException("Set-Cookie isn't set with header(...): use .cookie(new Cookie(...)), which"
                + " keeps the cookie's attributes right.");
        }
        List<Map.Entry<String, String>> more = new ArrayList<>(headers);
        more.add(Map.entry(name, value));
        return new Response<>(status, body, List.copyOf(more), cookies);
    }

    /** Sets {@code Location}. */
    public Response<T> location(String location) {
        return header("Location", location);
    }

    /** Sets {@code Location}. */
    public Response<T> location(URI location) {
        return location(location.toString());
    }

    /**
     * Sets {@code ETag}, quoting {@code tag} when it isn't already, such as {@code "v42"}.
     * Weak tags ({@code W/"..."}) are kept as given.
     */
    public Response<T> eTag(String tag) {
        Objects.requireNonNull(tag, "tag");
        boolean quoted = tag.startsWith("W/\"") || (tag.length() > 1 && tag.startsWith("\"") && tag.endsWith("\""));
        return header("ETag", quoted ? tag : "\"" + tag + "\"");
    }

    /** Sets {@code Cache-Control}, such as {@code "max-age=60"} or {@code "no-store"}. */
    public Response<T> cacheControl(String value) {
        return header("Cache-Control", value);
    }

    /** Adds a cookie. */
    public Response<T> cookie(Cookie cookie) {
        Objects.requireNonNull(cookie, "cookie");
        List<Cookie> more = new ArrayList<>(cookies);
        more.add(cookie);
        return new Response<>(status, body, headers, List.copyOf(more));
    }

    /** The status code. */
    public int status() {
        return status;
    }

    /** The body, or null when there's none. */
    public T body() {
        return body;
    }

    /** The headers in the order they were added. */
    public List<Map.Entry<String, String>> headers() {
        return headers;
    }

    /** The cookies in the order they were added. */
    public List<Cookie> cookies() {
        return cookies;
    }

    @Override
    public String toString() {
        return "Response[" + status + (body == null ? "" : ", " + body) + "]";
    }
}
