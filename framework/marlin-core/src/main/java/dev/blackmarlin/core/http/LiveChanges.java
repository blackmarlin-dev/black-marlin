package dev.blackmarlin.core.http;

import dev.blackmarlin.core.access.AccessCheck;
import dev.blackmarlin.core.access.AccessSource;
import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Broadcast;
import dev.blackmarlin.core.spi.DataScope;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Live changes (ADR 0043): a server-sent event stream at {@code GET /_marlin/changes} (under the
 * global prefix) that tells
 * the TypeScript client's cache what changed, so open screens refresh it without a reload, even
 * when another user changed it. On when {@code marlin.client.changes.enabled} is true.
 *
 * <ul>
 *   <li>After a POST, PUT, PATCH or DELETE route succeeds, its path and {@code @Changes} tags are
 *       sent. Never the data or the arguments: the client refetches what it shows, with the
 *       caller's own access.
 *   <li>{@link #publish} sends tags from code outside routes, such as a job or a message handler;
 *       marlin-cache sends a cache's name when {@code @CacheEvict} runs.
 *   <li>Each stream hears only changes of its tenant (the app's {@link DataScope}), and only the
 *       tags and paths of GET routes its caller may call by their access rules.
 *   <li>Changes reach every instance on the app's {@link Broadcast}. When the broadcast reports a
 *       gap, the streams close, so their clients reconnect and refresh everything.
 * </ul>
 */
public final class LiveChanges implements Broadcast.Subscriber {

    /** Where clients listen, under the app's global prefix. */
    public static final String PATH = "/_marlin/changes";
    /** The setting that turns it on. */
    public static final String ENABLED = "marlin.client.changes.enabled";
    static final String BROADCAST_CHANNEL = "marlin.changes";
    private static final String METADATA = "META-INF/marlin/marlin-metadata.json";
    /** marlin-data's scope inside {@code tenants.acrossTenants(...)}. */
    private static final String ACROSS = "across-tenants";

    /** What a route reads or changes, from the compiled metadata. */
    private record Tags(String path, List<String> reads, List<String> changes) {
    }

    /** A listening stream: its tenant, and the tags and paths of the GET routes its caller may call. */
    private record Listener(EventStream stream, String scope, Set<String> tags, List<String> paths) {
    }

    private final Set<Listener> listeners = ConcurrentHashMap.newKeySet();
    private volatile boolean enabled;
    private volatile Broadcast broadcast;
    private volatile Map<String, Tags> bySource = Map.of();
    private Supplier<List<Route>> routes = List::of;
    private Supplier<List<Authenticator>> authenticators = List::of;
    private Supplier<AccessSource> source = () -> AccessSource.TOKEN;
    private Supplier<DataScope> scope = () -> null;
    /** The app's scope, looked up on first use, once every provider is registered. */
    private volatile Optional<DataScope> resolvedScope;

    /**
     * Turns live changes on when the config says so. MarlinApp calls it as the app starts, then
     * adds {@link #serve} as the route at {@link #PATH}.
     *
     * @return whether they're on
     */
    public boolean start(boolean enabled, ClassLoader loader, Supplier<List<Route>> routes, Supplier<List<Authenticator>> authenticators,
                         Supplier<AccessSource> source, Supplier<DataScope> scope) {
        if (!enabled) {
            return false;
        }
        this.routes = routes;
        this.authenticators = authenticators;
        this.source = source;
        this.scope = scope;
        this.bySource = metadata(loader);
        // Last: requests that see it on see the fields above.
        this.enabled = true;
        return true;
    }

    /**
     * Tells listening clients that data with these tags changed, such as from a job or a message
     * handler: they refetch what reads them. In a tenant's work, only that tenant's clients hear
     * it. Does nothing when live changes are off.
     *
     * @param tags cache tags, as in {@code @Reads}
     */
    public void publish(String... tags) {
        publish(null, List.of(tags));
    }

    /** The streams listening on this instance. */
    public int listening() {
        return listeners.size();
    }

    /** After a route answered: a change that succeeded is sent with its path and tags. */
    void routed(DefaultContext ctx) {
        Route route = ctx.route();
        if (!enabled || route == null || route.internal()) {
            return;
        }
        HttpMethod method = route.method();
        int status = ctx.finalStatus();
        if (method == HttpMethod.GET || method == HttpMethod.HEAD || method == HttpMethod.OPTIONS || status < 200 || status >= 300) {
            return;
        }
        Tags tags = bySource.get(route.source());
        publish(base(tags == null ? route.path() : tags.path()), tags == null ? List.of() : tags.changes());
    }

    private void publish(String base, List<String> tags) {
        if (!enabled || (base == null && tags.isEmpty())) {
            return;
        }
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("scope", currentScope());
        change.put("path", base);
        change.put("tags", tags);
        String message = Json.write(change);
        Broadcast to = broadcast;
        if (to == null) {
            deliver(message);
        } else {
            to.publish(BROADCAST_CHANNEL, message);
        }
    }

    @Override
    public void connect(Broadcast broadcast) {
        broadcast.subscribe(BROADCAST_CHANNEL, new Broadcast.Listener() {
            @Override
            public void onMessage(String message) {
                deliver(message);
            }

            @Override
            public void onGap() {
                // Changes may have been missed: clients reconnect and refresh everything they show.
                listeners.forEach(listener -> listener.stream().close());
            }
        });
        this.broadcast = broadcast;
    }

    /** The route at {@link #PATH}: a stream that hears the changes its caller may see. */
    public void serve(Context ctx) throws Exception {
        Principal caller = AccessCheck.caller(ctx, authenticators.get(), source.get()).orElse(null);
        Set<String> tags = new LinkedHashSet<>();
        List<String> paths = new ArrayList<>();
        for (Route route : routes.get()) {
            if (route.method() != HttpMethod.GET || route.internal() || !callable(route, caller)) {
                continue;
            }
            Tags known = bySource.get(route.source());
            paths.add(known == null ? route.path() : known.path());
            if (known != null) {
                tags.addAll(known.reads());
            }
        }
        String scope = currentScope();
        ctx.events(stream -> {
            Listener listener = new Listener(stream, scope, Set.copyOf(tags), List.copyOf(paths));
            listeners.add(listener);
            stream.onClose(() -> listeners.remove(listener));
        });
    }

    /** Whether {@code caller} may call the route, by its access rules: public routes have none. */
    private static boolean callable(Route route, Principal caller) throws Exception {
        for (Middleware middleware : route.middlewares()) {
            if (middleware instanceof AccessCheck check && !check.allows(caller)) {
                return false;
            }
        }
        return true;
    }

    private void deliver(String message) {
        if (!(Json.parse(message) instanceof Map<?, ?> change)) {
            return;
        }
        Object scope = change.get("scope");
        String base = change.get("path") instanceof String path ? path : null;
        List<?> tags = change.get("tags") instanceof List<?> list ? list : List.of();
        for (Listener listener : listeners) {
            // A change across every tenant, such as a job's, reaches them all; each refetches its own data.
            if (!ACROSS.equals(scope) && !Objects.equals(listener.scope(), scope)) {
                continue;
            }
            List<Object> heard = tags.stream().filter(listener.tags()::contains).map(Object.class::cast).toList();
            boolean pathHeard = base != null
                && listener.paths().stream().anyMatch(p -> base.isEmpty() || p.equals(base) || p.startsWith(base + "/"));
            if (heard.isEmpty() && !pathHeard) {
                continue;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", pathHeard ? base : null);
            data.put("tags", heard);
            listener.stream().send(ServerEvent.of(data).name("changes"));
        }
    }

    /** A change's path up to its first parameter, as the client compares it: {@code /orders/{id}} is {@code /orders}. */
    static String base(String path) {
        int parameter = path.indexOf("/{");
        String base = parameter < 0 ? path : path.substring(0, parameter);
        return base.equals("/") ? "" : base.replaceAll("/+$", "");
    }

    private String currentScope() {
        Optional<DataScope> s = resolvedScope;
        if (s == null) {
            s = Optional.ofNullable(scope.get());
            resolvedScope = s;
        }
        return s.map(DataScope::dataScope).orElse(null);
    }

    /** Each route's path and tags, by handler, from every marlin-metadata.json on the classpath. */
    private static Map<String, Tags> metadata(ClassLoader loader) {
        Map<String, Tags> out = new HashMap<>();
        try {
            Enumeration<URL> files = loader.getResources(METADATA);
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    if (Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)) instanceof Map<?, ?> meta
                        && meta.get("routes") instanceof List<?> list) {
                        for (Object entry : list) {
                            if (entry instanceof Map<?, ?> route && route.get("handler") instanceof String handler
                                && route.get("path") instanceof String path) {
                                out.put(handler, new Tags(path, strings(route.get("reads")), strings(route.get("changes"))));
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + METADATA, e);
        }
        return Map.copyOf(out);
    }

    private static List<String> strings(Object value) {
        return value instanceof List<?> list ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of();
    }
}
