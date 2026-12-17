package dev.blackmarlin.core.http;

import java.util.List;

/**
 * One registered route.
 *
 * @param method      HTTP method
 * @param path        path pattern such as {@code /users/{id}}
 * @param middlewares route middleware, guards first, run after global middleware
 * @param handler     the handler
 * @param source      where the route was declared, for example {@code com.acme.UsersController#findOne}
 * @param internal    true for framework routes (health, Dev UI, OpenAPI), which the global prefix skips
 */
public record Route(HttpMethod method, String path, List<Middleware> middlewares, Handler handler,
                    String source, boolean internal) {

    public Route {
        path = normalize(path);
        middlewares = List.copyOf(middlewares);
    }

    /** Joins and normalizes path parts: one leading slash, no trailing slash, no empty segments. */
    public static String normalize(String... parts) {
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null) {
                continue;
            }
            for (String segment : part.split("/")) {
                if (!segment.isEmpty()) {
                    out.append('/').append(segment);
                }
            }
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    /** The path with parameter names erased, used to detect conflicting routes. */
    String shape() {
        return path.replaceAll("\\{[^/]+}", "{}");
    }
}
