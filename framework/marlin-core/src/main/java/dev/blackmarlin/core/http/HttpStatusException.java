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

    public HttpStatusException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public int status() {
        return status;
    }

    /**
     * The status the route answers with. The same as {@link #status()}, except for exceptions
     * about another service's answer: a failed call to it answers 502 here, while its
     * {@code status()} is what the other service said.
     */
    public final int responseStatus() {
        return status;
    }

    /**
     * The problem document's {@code detail}: what the caller is told. The message by default;
     * exceptions whose message is for the server log, such as a failed call to another service,
     * return less. The dev profile always sends the full message.
     */
    public String detail() {
        return getMessage();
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
