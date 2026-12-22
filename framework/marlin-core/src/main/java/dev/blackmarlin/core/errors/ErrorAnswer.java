package dev.blackmarlin.core.errors;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What an exception answers: a status, and optionally the problem's type, title, detail and more
 * members. A route writes it as an RFC 9457 problem; an rpc answers the gRPC code for the status,
 * with the members as {@code google.rpc.ErrorInfo} metadata. Each method returns a new answer.
 *
 * <pre>{@code
 * ErrorAnswer.status(402).title("Payment declined").with("retryAfter", 30)
 * }</pre>
 */
public final class ErrorAnswer {

    private static final Set<String> RESERVED = Set.of("type", "title", "status", "detail", "instance", "errors");

    private final int status;
    private final String type;
    private final String title;
    private final String detail;
    private final Map<String, Object> members;

    private ErrorAnswer(int status, String type, String title, String detail, Map<String, Object> members) {
        this.status = status;
        this.type = type;
        this.title = title;
        this.detail = detail;
        this.members = members;
    }

    /**
     * An answer with this status. Without a detail, the exception's message is the detail.
     *
     * @param status the HTTP status, from 400 to 599
     * @return the answer
     */
    public static ErrorAnswer status(int status) {
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("An error answers a status from 400 to 599, not " + status + ". Use a 4xx status"
                + " for the caller's mistakes and a 5xx status for the app's.");
        }
        return new ErrorAnswer(status, null, null, null, Map.of());
    }

    /** The problem's {@code type}: a URI naming the kind of error, such as {@code https://acme.dev/errors/declined}. */
    public ErrorAnswer type(String type) {
        try {
            URI.create(type);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("An error's type is a URI, such as https://acme.dev/errors/declined; \""
                + type + "\" isn't one: " + e.getMessage());
        }
        return new ErrorAnswer(status, type, title, detail, members);
    }

    /** The problem's {@code title}: short, the same for every error of this kind. */
    public ErrorAnswer title(String title) {
        return new ErrorAnswer(status, type, title, detail, members);
    }

    /** The problem's {@code detail}: about this occurrence. Without one, the exception's message is used. */
    public ErrorAnswer detail(String detail) {
        return new ErrorAnswer(status, type, title, detail, members);
    }

    /**
     * Another member of the problem, such as {@code retryAfter}. It's written as JSON for a route,
     * and as text in the {@code ErrorInfo} metadata for an rpc.
     *
     * @param name  the member's name; not one of the problem's own (type, title, status, detail,
     *              instance, errors)
     * @param value the value
     * @return the answer
     */
    public ErrorAnswer with(String name, Object value) {
        if (RESERVED.contains(name)) {
            throw new IllegalArgumentException("\"" + name + "\" is one of the problem's own members. Set it with "
                + (name.equals("type") || name.equals("title") || name.equals("detail") ? name + "(...)" : "ErrorAnswer.status(...)")
                + ", or pick another name.");
        }
        Map<String, Object> more = new LinkedHashMap<>(members);
        more.put(name, value);
        return new ErrorAnswer(status, type, title, detail, java.util.Collections.unmodifiableMap(more));
    }

    public int status() {
        return status;
    }

    /** The type, or null for {@code about:blank}. */
    public String type() {
        return type;
    }

    /** The title, or null for the status's reason. */
    public String title() {
        return title;
    }

    /** The detail, or null for the exception's message. */
    public String detail() {
        return detail;
    }

    /** The other members, in the order added. */
    public Map<String, Object> members() {
        return members;
    }

    @Override
    public String toString() {
        return "ErrorAnswer[" + status + (title == null ? "" : " " + title) + (members.isEmpty() ? "" : " " + members) + "]";
    }
}
