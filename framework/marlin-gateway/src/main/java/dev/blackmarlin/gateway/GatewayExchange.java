package dev.blackmarlin.gateway;

import dev.blackmarlin.core.http.Context;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A request on its way upstream: the incoming {@link Context}, and the headers and path the
 * upstream will get, which {@link GatewayFilter}s may change.
 */
public final class GatewayExchange {

    private final String route;
    private final Context context;
    private final Map<String, List<String>> headers = new LinkedHashMap<>();
    private String path;

    GatewayExchange(String route, Context context, String path) {
        this.route = route;
        this.context = context;
        this.path = path;
    }

    /** The route's name under {@code marlin.gateway.routes}. */
    public String route() {
        return route;
    }

    /** The incoming request, and the response when a filter answers itself. */
    public Context context() {
        return context;
    }

    /** The path sent upstream, after {@code strip-prefix}, without the query string. */
    public String path() {
        return path;
    }

    /** Sends the request upstream to another path. */
    public GatewayExchange path(String path) {
        this.path = path.startsWith("/") ? path : "/" + path;
        return this;
    }

    /** Sets a header sent upstream, replacing any value it had. */
    public GatewayExchange header(String name, String value) {
        headers.remove(key(name));
        headers.computeIfAbsent(key(name), k -> new ArrayList<>()).add(value);
        return this;
    }

    /** Leaves a header out of the upstream request. */
    public GatewayExchange removeHeader(String name) {
        headers.remove(key(name));
        return this;
    }

    /** A header as it will be sent upstream. */
    public List<String> header(String name) {
        return headers.getOrDefault(key(name), List.of());
    }

    void add(String name, String value) {
        headers.computeIfAbsent(key(name), k -> new ArrayList<>()).add(value);
    }

    Map<String, List<String>> headers() {
        return headers;
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
