package dev.blackmarlin.gateway;

import dev.blackmarlin.client.Instances;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.HttpMethod;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * One route under {@code marlin.gateway.routes.<name>}: which requests it takes, who may send
 * them, and where they go.
 *
 * @param name         its name in config
 * @param pattern      the path as configured, such as {@code /api/orders/**}
 * @param prefix       the path before {@code /**}, or the whole path when it has none
 * @param rest         whether the path ends in {@code /**}, matching everything under it
 * @param methods      the methods it takes; empty for all
 * @param upstream     where requests go
 * @param stripPrefix  how many leading path segments to drop before sending upstream
 * @param access       who may call it; null for public
 * @param timeout      how long the upstream has to answer
 * @param forwardAuthorization whether the caller's Authorization header goes upstream
 */
record GatewayRoute(String name, String pattern, String prefix, boolean rest, Set<HttpMethod> methods, Instances upstream,
                    int stripPrefix, AccessRule access, Duration timeout, boolean forwardAuthorization) {

    static final String PREFIX = "marlin.gateway.routes.";

    /** Whether it takes this request. */
    boolean matches(HttpMethod method, String path) {
        if (!methods.isEmpty() && !methods.contains(method)) {
            return false;
        }
        if (!rest) {
            return path.equals(prefix) || path.equals(prefix + "/");
        }
        return prefix.isEmpty() || path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /** The routes in config, most specific first: longer paths, then exact paths before {@code /**}. */
    static List<GatewayRoute> fromConfig(Config config) {
        Set<String> names = new TreeSet<>();
        for (String key : config.keys()) {
            if (key.startsWith(PREFIX)) {
                String rest = key.substring(PREFIX.length());
                int dot = rest.indexOf('.');
                names.add(dot < 0 ? rest : rest.substring(0, dot));
            }
        }
        List<GatewayRoute> routes = new ArrayList<>();
        for (String name : names) {
            routes.add(of(config, name));
        }
        routes.sort(Comparator.comparingInt((GatewayRoute r) -> -r.prefix().length()).thenComparing(GatewayRoute::rest));
        for (int i = 0; i < routes.size(); i++) {
            for (int j = i + 1; j < routes.size(); j++) {
                GatewayRoute a = routes.get(i);
                GatewayRoute b = routes.get(j);
                boolean sameMethods = a.methods().isEmpty() || b.methods().isEmpty()
                    || a.methods().stream().anyMatch(b.methods()::contains);
                if (a.prefix().equals(b.prefix()) && a.rest() == b.rest() && sameMethods) {
                    throw new ConfigException("Gateway routes " + a.name() + " and " + b.name() + " both take " + a.pattern()
                        + ", so one would never be used. Give one other methods or another path, or remove it.");
                }
            }
        }
        return routes;
    }

    private static GatewayRoute of(Config config, String name) {
        String p = PREFIX + name + ".";
        String path = config.get(p + "path").map(String::strip).filter(v -> !v.isEmpty()).orElseThrow(() -> new ConfigException(
            "Gateway route " + name + " has no path. Add " + p + "path, such as /api/" + name + "/** (** takes the rest of the"
                + " path)."));
        if (!path.startsWith("/")) {
            throw new ConfigException(p + "path is " + path + ". Start it with /, as in /" + path + ".");
        }
        boolean rest = path.equals("/**") || path.endsWith("/**");
        String prefix = rest ? path.substring(0, path.length() - 3) : path;
        if (prefix.contains("*")) {
            throw new ConfigException(p + "path is " + path + ", but * only works as /** at the end. Write it as "
                + prefix.substring(0, prefix.indexOf('*')).replaceAll("/+$", "") + "/**.");
        }
        if (prefix.length() > 1 && prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        Set<HttpMethod> methods = EnumSet.noneOf(HttpMethod.class);
        for (String m : config.getList(p + "methods")) {
            try {
                methods.add(HttpMethod.valueOf(m.strip().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new ConfigException(p + "methods has " + m.strip() + ", which isn't an HTTP method. Use GET, POST, PUT,"
                    + " PATCH, DELETE, HEAD or OPTIONS.");
            }
        }
        String to = config.get(p + "to").map(String::strip).filter(v -> !v.isEmpty()).orElseThrow(() -> new ConfigException(
            "Gateway route " + name + " doesn't say where requests go. Add " + p + "to: a URL such as http://localhost:8081, or a"
                + " service name looked up like a client's marlin.clients.<name>.service."));
        Instances upstream = to.startsWith("http://") || to.startsWith("https://")
            ? Instances.fixed(name, Instances.urls(List.of(to), p + "to"), config.getDuration("marlin.discovery.eject-for",
                Instances.EJECT_FOR))
            : Instances.fromConfig(config, name, to);
        int strip = config.getInt(p + "strip-prefix", 0);
        if (strip < 0) {
            throw new ConfigException(p + "strip-prefix is " + strip + ". Use 0 to keep the path, or how many leading segments"
                + " to drop.");
        }
        return new GatewayRoute(name, path, prefix.equals("/") && rest ? "" : prefix, rest, methods, upstream, strip,
            access(config, name, p), config.getDuration(p + "timeout", Duration.ofSeconds(30)),
            config.getBoolean(p + "forward-authorization", true));
    }

    /** The route's access rule, or null for public; a route that doesn't say fails (deny by default). */
    private static AccessRule access(Config config, String name, String p) {
        List<String> roles = config.getList(p + "access.roles");
        List<String> permissions = config.getList(p + "access.permissions");
        String access = config.get(p + "access").map(String::strip).orElse("");
        if (!roles.isEmpty() || !permissions.isEmpty()) {
            AccessRule rule = AccessRule.authenticated();
            if (!roles.isEmpty()) {
                rule = rule.anyRole(roles.stream().map(String::strip).toArray(String[]::new));
            }
            if (!permissions.isEmpty()) {
                rule = rule.anyPermission(permissions.stream().map(String::strip).toArray(String[]::new));
            }
            return rule;
        }
        return switch (access) {
            case "public" -> null;
            case "authenticated" -> AccessRule.authenticated();
            case "" -> throw new ConfigException("Gateway route " + name + " doesn't say who may call it, and routes are closed"
                + " until they do. Add " + p + "access: public, authenticated, or roles or permissions, such as"
                + " `access: { roles: [admin] }`.");
            default -> throw new ConfigException(p + "access is " + access + ", which isn't public or authenticated. For roles,"
                + " write `access: { roles: [" + access + "] }`; for permissions, `access: { permissions: [" + access + "] }`.");
        };
    }

    /** The upstream's address for a request: its base path, then {@code path}, then the query. */
    static URI target(URI base, String path, String rawQuery) {
        String basePath = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        String query = rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery;
        return URI.create(base.getScheme() + "://" + base.getRawAuthority() + basePath + path + query);
    }

    /** {@code rawPath} without its first {@code segments} segments, always starting with /. */
    static String strip(String rawPath, int segments) {
        // Empty segments are dropped, as routes match the path without them.
        String path = rawPath.replaceAll("/{2,}", "/");
        for (int i = 0; i < segments && path.length() > 1; i++) {
            int next = path.indexOf('/', 1);
            path = next < 0 ? "/" : path.substring(next);
        }
        return path.isEmpty() ? "/" : path;
    }
}
