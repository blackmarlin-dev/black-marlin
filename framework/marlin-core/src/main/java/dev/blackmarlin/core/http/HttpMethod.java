package dev.blackmarlin.core.http;

/** HTTP methods Black Marlin routes. */
public enum HttpMethod {
    GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS;

    /** Parses a method name, or returns {@code null} for one Black Marlin doesn't route. */
    public static HttpMethod parse(String name) {
        for (HttpMethod m : values()) {
            if (m.name().equalsIgnoreCase(name)) {
                return m;
            }
        }
        return null;
    }
}
