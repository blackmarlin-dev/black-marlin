package dev.blackmarlin.core.http;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Matches requests to routes. Each method and path shape has exactly one handler; a second one
 * fails startup with both sources named.
 */
public final class Router {

    /** A matched route and its decoded path parameters. */
    public record Match(Route route, Map<String, String> params) {
    }

    private final List<Route> routes = new ArrayList<>();

    public void add(Route route) {
        for (Route existing : routes) {
            if (existing.method() == route.method() && existing.shape().equals(route.shape())) {
                throw new IllegalStateException("Route conflict: " + route.method() + " " + route.path()
                    + " is declared by " + existing.source() + " and " + route.source()
                    + ". Each method and path has one handler.");
            }
        }
        routes.add(route);
    }

    public List<Route> routes() {
        return Collections.unmodifiableList(routes);
    }

    public Optional<Match> match(HttpMethod method, String path) {
        String[] requested = segments(path);
        Match fallback = null;
        for (Route route : routes) {
            if (route.method() != method && !(method == HttpMethod.HEAD && route.method() == HttpMethod.GET)) {
                continue;
            }
            Map<String, String> params = matchSegments(segments(route.path()), requested);
            if (params != null) {
                if (!route.path().contains("{")) {
                    return Optional.of(new Match(route, params));
                }
                // Prefer literal segments over parameters, from the left: /users/me beats /users/{id},
                // and /stars/totals/{user} beats /stars/{owner}/{repo} whichever was declared first.
                if (fallback == null || moreLiteral(segments(route.path()), segments(fallback.route().path()))) {
                    fallback = new Match(route, params);
                }
            }
        }
        return Optional.ofNullable(fallback);
    }

    /** Methods registered for a path, used to answer 405 with an Allow header. */
    public List<HttpMethod> methodsFor(String path) {
        String[] requested = segments(path);
        List<HttpMethod> methods = new ArrayList<>();
        for (Route route : routes) {
            if (matchSegments(segments(route.path()), requested) != null) {
                methods.add(route.method());
            }
        }
        return methods;
    }

    private static String[] segments(String path) {
        String normalized = Route.normalize(path);
        return normalized.equals("/") ? new String[0] : normalized.substring(1).split("/");
    }

    /** Whether {@code a} has a literal segment where {@code b} first has a parameter. */
    private static boolean moreLiteral(String[] a, String[] b) {
        for (int i = 0; i < a.length && i < b.length; i++) {
            boolean paramA = a[i].startsWith("{");
            boolean paramB = b[i].startsWith("{");
            if (paramA != paramB) {
                return paramB;
            }
        }
        return false;
    }

    private static Map<String, String> matchSegments(String[] pattern, String[] actual) {
        if (pattern.length != actual.length) {
            return null;
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (int i = 0; i < pattern.length; i++) {
            String p = pattern[i];
            if (p.startsWith("{") && p.endsWith("}")) {
                params.put(p.substring(1, p.length() - 1),
                    URLDecoder.decode(actual[i].replace("+", "%2B"), StandardCharsets.UTF_8));
            } else if (!p.equals(actual[i])) {
                return null;
            }
        }
        return params;
    }
}
