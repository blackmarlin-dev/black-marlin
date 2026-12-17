package dev.blackmarlin.core.http;

/**
 * Ends a request with an HTTP status. The response body is an RFC 9457 problem document with
 * the message as its {@code detail}.
 */
public class HttpStatusException extends RuntimeException {

    private final int status;

    public HttpStatusException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }

    public static HttpStatusException badRequest(String message) {
        return new HttpStatusException(400, message);
    }

    public static HttpStatusException notFound(String message) {
        return new HttpStatusException(404, message);
    }

    public static HttpStatusException unauthorized(String message) {
        return new HttpStatusException(401, message);
    }

    public static HttpStatusException conflict(String message) {
        return new HttpStatusException(409, message);
    }
}
