package dev.blackmarlin.core.http;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Matches requests to routes. Each method and path shape has exactly one handler; a second one
 * fails startup with both sources named.
 *
 * <p>Routes without parameters are found in a map by their path. Routes with parameters are split
 * into segments once, when added, and grouped by segment count and then by their first segment,
 * so a request is compared only with routes of its length under the same first segment (or
 * starting with a parameter), and nothing is allocated until one matches (ADR 0046).
 */
public final class Router {

    /** A matched route and its decoded path parameters. */
    public record Match(Route route, Map<String, String> params) {
    }

    /** A route split into segments once. {@code names[i]} is the parameter's name, or null for a literal segment. */
    private record Entry(Route route, String[] segments, String[] names) {

        static Entry of(Route route) {
            String path = route.path();
            String[] segments = path.equals("/") ? new String[0] : path.substring(1).split("/");
            String[] names = new String[segments.length];
            for (int i = 0; i < segments.length; i++) {
                String s = segments[i];
                if (s.startsWith("{") && s.endsWith("}")) {
                    names[i] = s.substring(1, s.length() - 1);
                }
            }
            return new Entry(route, segments, names);
        }
    }

    /**
     * Routes with parameters and the same number of segments. Those whose first segment is literal
     * are kept by that segment, sorted, so a request finds its group by binary search without
     * cutting the segment out; those starting with a parameter are kept apart. A route under the
     * request's first segment always beats one starting with a parameter (literal segments win from
     * the left), so the second group is searched only when the first has no match.
     */
    private static final class Bucket {
        private final List<String> firsts = new ArrayList<>();
        private final List<List<Entry>> byFirst = new ArrayList<>();
        private final List<Entry> paramFirst = new ArrayList<>();

        void add(Entry entry) {
            String first = entry.segments()[0];
            if (first.startsWith("{")) {
                paramFirst.add(entry);
                return;
            }
            int at = Collections.binarySearch(firsts, first);
            if (at < 0) {
                at = -at - 1;
                firsts.add(at, first);
                byFirst.add(at, new ArrayList<>());
            }
            byFirst.get(at).add(entry);
        }

        /** The routes whose first segment is {@code path[start, end)}, or null. */
        List<Entry> forFirst(String path, int start, int end) {
            int low = 0;
            int high = firsts.size() - 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                int c = compare(firsts.get(mid), path, start, end);
                if (c < 0) {
                    low = mid + 1;
                } else if (c > 0) {
                    high = mid - 1;
                } else {
                    return byFirst.get(mid);
                }
            }
            return null;
        }

        /** {@code a.compareTo(path.substring(start, end))}, without the substring. */
        private static int compare(String a, String path, int start, int end) {
            int length = end - start;
            int n = Math.min(a.length(), length);
            for (int i = 0; i < n; i++) {
                int c = a.charAt(i) - path.charAt(start + i);
                if (c != 0) {
                    return c;
                }
            }
            return a.length() - length;
        }
    }

    private final List<Route> routes = new ArrayList<>();
    /** Every route in the order added, for the methods a path allows. */
    private final List<Entry> entries = new ArrayList<>();
    /** Routes without parameters, by path, in the order added. */
    private final Map<String, List<Route>> literal = new HashMap<>();
    /** Routes with parameters, by segment count. */
    private final List<Bucket> withParams = new ArrayList<>();
    /** "METHOD shape" of every route, to refuse a second handler for the same one. */
    private final Map<String, Route> shapes = new HashMap<>();

    public void add(Route route) {
        Route existing = shapes.putIfAbsent(route.method() + " " + route.shape(), route);
        if (existing != null) {
            throw new IllegalStateException("Route conflict: " + route.method() + " " + route.path()
                + " is declared by " + existing.source() + " and " + route.source()
                + ". Each method and path has one handler.");
        }
        routes.add(route);
        Entry entry = Entry.of(route);
        entries.add(entry);
        if (route.path().contains("{")) {
            int count = entry.segments().length;
            while (withParams.size() <= count) {
                withParams.add(new Bucket());
            }
            withParams.get(count).add(entry);
        } else {
            literal.computeIfAbsent(route.path(), path -> new ArrayList<>(1)).add(route);
        }
    }

    public List<Route> routes() {
        return Collections.unmodifiableList(routes);
    }

    public Optional<Match> match(HttpMethod method, String path) {
        String requested = normalized(path);
        List<Route> exact = literal.get(requested);
        if (exact != null) {
            for (Route route : exact) {
                if (allows(route, method)) {
                    return Optional.of(new Match(route, Map.of()));
                }
            }
        }
        int count = count(requested);
        if (count >= withParams.size()) {
            return Optional.empty();
        }
        Bucket bucket = withParams.get(count);
        int end = requested.indexOf('/', 1);
        List<Entry> sameFirst = bucket.forFirst(requested, 1, end < 0 ? requested.length() : end);
        Entry best = sameFirst == null ? null : best(sameFirst, method, requested);
        if (best == null) {
            best = best(bucket.paramFirst, method, requested);
        }
        return best == null ? Optional.empty() : Optional.of(new Match(best.route(), params(best, requested)));
    }

    /** The best of {@code entries} for the request, or null. */
    private static Entry best(List<Entry> entries, HttpMethod method, String requested) {
        Entry best = null;
        for (Entry entry : entries) {
            // Prefer literal segments over parameters, from the left: /users/me beats /users/{id},
            // and /stars/totals/{user} beats /stars/{owner}/{repo} whichever was declared first.
            if (allows(entry.route(), method) && matches(entry, requested)
                && (best == null || moreLiteral(entry.segments(), best.segments()))) {
                best = entry;
            }
        }
        return best;
    }

    /** Methods registered for a path, used to answer 405 with an Allow header. */
    public List<HttpMethod> methodsFor(String path) {
        String requested = normalized(path);
        int count = count(requested);
        List<HttpMethod> methods = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.segments().length == count && matches(entry, requested)) {
                methods.add(entry.route().method());
            }
        }
        return methods;
    }

    private static boolean allows(Route route, HttpMethod method) {
        return route.method() == method || (method == HttpMethod.HEAD && route.method() == HttpMethod.GET);
    }

    /**
     * The path as {@link Route#normalize} writes it. The pipeline passes paths that already are
     * (one leading slash, no empty segments, no trailing slash), so those are checked, not copied.
     */
    private static String normalized(String path) {
        int length = path.length();
        if (length > 0 && path.charAt(0) == '/'
            && (length == 1 || (path.charAt(length - 1) != '/' && path.indexOf("//") < 0))) {
            return path;
        }
        return Route.normalize(path);
    }

    /** Segments in a normalized path. */
    private static int count(String path) {
        if (path.length() == 1) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '/') {
                count++;
            }
        }
        return count;
    }

    /** Whether a normalized path with as many segments as the entry matches its literal segments. */
    private static boolean matches(Entry entry, String path) {
        String[] segments = entry.segments();
        String[] names = entry.names();
        int start = 1;
        for (int i = 0; i < segments.length; i++) {
            int end = path.indexOf('/', start);
            if (end < 0) {
                end = path.length();
            }
            if (names[i] == null) {
                String s = segments[i];
                if (s.length() != end - start || !path.regionMatches(start, s, 0, s.length())) {
                    return false;
                }
            }
            start = end + 1;
        }
        return true;
    }

    /** The matched entry's parameters, cut from the path. */
    private static Map<String, String> params(Entry entry, String path) {
        String[] names = entry.names();
        String firstName = null;
        String firstValue = null;
        Map<String, String> more = null;
        int start = 1;
        for (String name : names) {
            int end = path.indexOf('/', start);
            if (end < 0) {
                end = path.length();
            }
            if (name != null) {
                // The path was decoded once already (PathDecoder); decoding again would turn %252F into a slash.
                String value = path.substring(start, end);
                if (firstName == null) {
                    firstName = name;
                    firstValue = value;
                } else {
                    if (more == null) {
                        more = new HashMap<>();
                        more.put(firstName, firstValue);
                    }
                    more.put(name, value);
                }
            }
            start = end + 1;
        }
        if (more != null) {
            return Map.copyOf(more);
        }
        return firstName == null ? Map.of() : Map.of(firstName, firstValue);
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
}
