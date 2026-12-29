package dev.blackmarlin.core.http;

import java.util.LinkedHashMap;
import java.util.Map;

/** Builds RFC 9457 problem documents ({@code application/problem+json}). */
public final class Problem {

    public static final String CONTENT_TYPE = "application/problem+json";

    private Problem() {
    }

    public static Map<String, Object> of(int status, String detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", reason(status));
        body.put("status", status);
        if (detail != null && !detail.isBlank()) {
            body.put("detail", detail);
        }
        return body;
    }

    /**
     * The problem for an exception's {@link dev.blackmarlin.core.errors.ErrorAnswer}: its status,
     * type and title (or {@code about:blank} and the status's reason), its detail, and its other
     * members.
     *
     * @param answer the answer
     * @return the problem
     */
    public static Map<String, Object> of(dev.blackmarlin.core.errors.ErrorAnswer answer) {
        Map<String, Object> body = of(answer.status(), answer.detail());
        if (answer.type() != null) {
            body.put("type", answer.type());
        }
        if (answer.title() != null) {
            body.put("title", answer.title());
        }
        body.putAll(answer.members());
        return body;
    }

    public static String reason(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 402 -> "Payment Required";
            case 409 -> "Conflict";
            case 410 -> "Gone";
            case 412 -> "Precondition Failed";
            case 413 -> "Content Too Large";
            case 415 -> "Unsupported Media Type";
            case 422 -> "Unprocessable Content";
            case 426 -> "Upgrade Required";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "HTTP " + status;
        };
    }
}
