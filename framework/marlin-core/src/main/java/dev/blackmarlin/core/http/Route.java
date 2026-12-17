package dev.blackmarlin.core.http;

import java.util.List;

/**
 * One registered route.
 *
 * @param method      HTTP method
 * @param path        path pattern such as {@code /users/{id}}
 * @param middlewares  route middleware, guards first, run after global middleware
 * @param interceptors the route's own interceptors, class-level first, run after the middleware
 * @param handler      the handler
 * @param source       where the route was declared, for example {@code com.acme.UsersController#findOne}
 * @param internal     true for framework routes (health, Dev UI, OpenAPI), which the global prefix
 *                     and global interceptors skip
 */
public record Route(HttpMethod method, String path, List<Middleware> middlewares, List<Interceptor> interceptors,
                    Handler handler, String source, boolean internal) {

    public Route {
        path = normalize(path);
        middlewares = List.copyOf(middlewares);
        interceptors = List.copyOf(interceptors);
    }

    /** A route without interceptors of its own. */
    public Route(HttpMethod method, String path, List<Middleware> middlewares, Handler handler, String source,
                 boolean internal) {
        this(method, path, middlewares, List.of(), handler, source, internal);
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
