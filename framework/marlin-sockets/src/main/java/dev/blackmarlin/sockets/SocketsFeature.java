package dev.blackmarlin.sockets;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.AccessCheck;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Cors;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Route;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.spi.Refusals;
import io.helidon.webserver.websocket.WsRouting;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Serves the app's {@link Socket} classes through the Helidon engine, on the app's port (ADR 0069).
 * When a client connects, it checks the {@code Origin}, a ticket if there is one, the socket's
 * access rule and guards; a refused client gets the reason as an HTTP problem. Signed-in pages
 * get tickets from {@code POST /_marlin/socket-ticket}. Connections are pinged, limited
 * ({@code marlin.sockets.*}), and closed with 1001 when the app shuts down. An app without
 * sockets is left alone.
 */
public final class SocketsFeature implements Feature {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.sockets");
    static final String TICKET_PATH = "/_marlin/socket-ticket";

    @Override
    public String name() {
        return "sockets";
    }

    @Override
    public void install(MarlinApp app) {
        List<SocketEndpoint> endpoints = app.container().find(SocketEndpoints.class).map(SocketEndpoints::list).orElse(List.of());
        if (endpoints.isEmpty()) {
            return;
        }
        SocketLimits limits = SocketLimits.from(app.config());
        boolean expose = app.config().hasProfile("dev") || app.config().hasProfile("test");
        List<String> origins = app.config().getList("marlin.cors.origins");
        boolean dev = app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"));
        Runtime runtime = new Runtime(app, Sockets.of(app.container()), limits, expose, new SocketTickets(limits.ticketLifetime()),
            Cors.fromConfig(app.config()), origins.contains("*"), new ConcurrentHashMap<>(), new SocketLog(dev));
        runtime.sockets().presence().configure(limits.presenceGrace(), limits.pingInterval());
        WsRouting.Builder routing = WsRouting.builder();
        for (SocketEndpoint endpoint : endpoints) {
            String path = Route.normalize(app.globalPrefix(), endpoint.path());
            routing.endpoint(path, () -> new SocketListener(endpoint, runtime));
            // A plain GET, or an upgrade that was refused, lands here.
            app.internalRoute(HttpMethod.GET, path, ctx -> runtime.answerHttp(ctx, path), endpoint.source());
        }
        app.internalRoute(HttpMethod.POST, TICKET_PATH, runtime::ticket, "marlin-sockets#ticket");
        if (dev) {
            // The Dev UI's sockets section: what's open on this instance, and the last messages.
            app.internalRoute(HttpMethod.GET, "/_marlin/api/sockets", ctx -> ctx.json(describe(app, endpoints, runtime)),
                "marlin-sockets#dev");
        }
        app.protocol(new SocketProtocol(routing, limits.maxMessageSize()));

        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "marlin-sockets-ticker");
            t.setDaemon(true);
            return t;
        });
        app.afterListen("sockets", running -> ticker.scheduleAtFixedRate(() -> {
            long now = System.nanoTime();
            for (Connection connection : runtime.sockets().connections()) {
                try {
                    connection.tick(now);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "Checking a connection to " + connection.path() + " failed", e);
                }
            }
            try {
                runtime.sockets().presence().tick(now);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Updating presence failed", e);
            }
        }, 1, 1, TimeUnit.SECONDS));
        // As shutdown starts, so clients reconnect to another instance while this one drains.
        app.onShutdown("sockets", () -> {
            List<Connection> open = List.copyOf(runtime.sockets().connections());
            for (Connection connection : open) {
                connection.close(CloseReason.GOING_AWAY, "Server shutting down");
            }
            // The server stops next; give the writers a moment to send the close frames first.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            for (Connection connection : open) {
                connection.awaitCloseSent(deadline - System.nanoTime());
            }
            ticker.shutdownNow();
            runtime.sockets().presence().shutdown();
        });
        LOG.log(System.Logger.Level.DEBUG, "WebSockets: " + endpoints.stream().map(SocketEndpoint::path)
            .collect(Collectors.joining(", ")));
    }

    /** {@code /_marlin/api/sockets}: the sockets, this instance's connections and rooms, and the last messages. */
    private static Map<String, Object> describe(MarlinApp app, List<SocketEndpoint> endpoints, Runtime runtime) {
        List<Map<String, Object>> sockets = new ArrayList<>();
        for (SocketEndpoint endpoint : endpoints) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("path", Route.normalize(app.globalPrefix(), endpoint.path()));
            s.put("source", endpoint.source());
            s.put("access", endpoint.accessSummary());
            s.put("messages", endpoint.messageTypes());
            s.put("sends", endpoint.sends());
            s.put("presence", endpoint.presence() ? Map.of("statuses", endpoint.statuses()) : null);
            sockets.add(s);
        }
        List<Map<String, Object>> connections = new ArrayList<>();
        for (Connection c : runtime.sockets().connections()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("path", c.path());
            m.put("subject", c.caller().map(Principal::subject).orElse(null));
            m.put("rooms", c.rooms().stream().sorted().toList());
            m.put("openedAt", c.openedAt().toString());
            m.put("received", c.received());
            m.put("sent", c.sent());
            m.put("queued", c.queued());
            connections.add(m);
        }
        connections.sort(java.util.Comparator.comparing(m -> (String) m.get("openedAt")));
        Map<String, List<Sockets.Member>> members = runtime.sockets().presence().rooms();
        Map<String, Integer> sizes = runtime.sockets().roomSizes();
        java.util.Set<String> names = new java.util.TreeSet<>(members.keySet());
        sizes.keySet().stream().filter(r -> !r.startsWith(Sockets.USER_ROOM)).forEach(names::add);
        List<Map<String, Object>> rooms = new ArrayList<>();
        for (String name : names) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("connections", sizes.getOrDefault(name, 0));
            List<Sockets.Member> in = members.get(name);
            m.put("members", in == null ? null : in.stream().map(member -> Map.of("subject", member.subject(),
                "status", member.status(), "since", member.since().toString(), "connections", member.connections())).toList());
            rooms.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sockets", sockets);
        out.put("connections", connections);
        out.put("rooms", rooms);
        out.put("messages", runtime.log().recent());
        out.put("kept", SocketLog.KEPT);
        return out;
    }

    /** What every connection shares. */
    record Runtime(MarlinApp app, Sockets sockets, SocketLimits limits, boolean expose, SocketTickets tickets,
                   Optional<Cors> cors, boolean anyOrigin, Map<String, Refusal> refusals, SocketLog log) {

        /**
         * The checks a client passes to connect, run as a request: the origin, the parameters
         * {@code @OnOpen} requires, a ticket, the access rule and the guards.
         *
         * @return who connected, or null for nobody on a {@code @Public} socket
         */
        Principal admit(SocketEndpoint endpoint, Context ctx) throws Exception {
            checkOrigin(ctx);
            for (String name : endpoint.requiredQuery()) {
                if (ctx.query(name).isEmpty()) {
                    throw HttpStatusException.badRequest(ctx.path() + " needs ?" + name + "=... to connect: "
                        + simple(endpoint.source()) + "'s @OnOpen takes it.");
                }
            }
            for (String name : endpoint.requiredHeaders()) {
                if (ctx.header(name).isEmpty()) {
                    throw HttpStatusException.badRequest(ctx.path() + " needs the " + name + " header to connect: "
                        + simple(endpoint.source()) + "'s @OnOpen takes it.");
                }
            }
            Optional<String> ticket = ctx.query("ticket");
            if (ticket.isPresent()) {
                Principal caller = tickets.take(ticket.get()).orElseThrow(() -> HttpStatusException.unauthorized("The socket"
                    + " ticket is unknown, used or expired. Get a new one from POST " + TICKET_PATH + " and connect within "
                    + Refusals.format(tickets.lifetime()) + "."));
                ctx.attribute(Principal.ATTRIBUTE, caller);
                ctx.attribute(Context.SUBJECT, caller.subject());
            }
            if (endpoint.access() != null) {
                endpoint.access().handle(ctx, () -> {
                });
            } else {
                // A public socket still knows who's there, if they signed in.
                AccessCheck.caller(ctx, app.authenticators(), app.accessSource());
            }
            for (Guard guard : endpoint.guards()) {
                if (!guard.canActivate(ctx)) {
                    throw new HttpStatusException(403, "Access denied by " + guard.getClass().getSimpleName() + ".");
                }
            }
            return Principal.current(ctx).orElse(null);
        }

        /**
         * Browsers send cookies when a page on any site opens a WebSocket, so a page on another
         * site could act as the user. A browser's connection must come from this site or one of
         * {@code marlin.cors.origins}; with {@code *} there, only when it carries no cookies.
         * Clients other than browsers send no {@code Origin}.
         */
        private void checkOrigin(Context ctx) {
            Optional<String> origin = ctx.header("Origin");
            if (origin.isEmpty() || sameSite(origin.get(), ctx.header("Host").orElse(""))) {
                return;
            }
            Cors listed = cors.orElse(null);
            if (listed != null && listed.allows(origin.get())) {
                if (!anyOrigin || ctx.header("Cookie").isEmpty()) {
                    return;
                }
                throw new HttpStatusException(403, "A page on " + origin.get() + " may not connect with cookies:"
                    + " marlin.cors.origins is *, which lets any site's page act as the user. List your sites in"
                    + " marlin.cors.origins instead of *.");
            }
            throw new HttpStatusException(403, "A page on " + origin.get() + " may not connect. If it's your site, add it"
                + " to marlin.cors.origins.");
        }

        private static boolean sameSite(String origin, String host) {
            try {
                URI uri = new URI(origin);
                if (uri.getHost() == null || host.isEmpty()) {
                    return false;
                }
                int port = uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
                URI asked = new URI("http://" + host);
                int askedPort = asked.getPort() >= 0 ? asked.getPort() : port;
                return uri.getHost().equalsIgnoreCase(asked.getHost()) && port == askedPort;
            } catch (java.net.URISyntaxException e) {
                return false;
            }
        }

        /** Keeps a refusal for the HTTP route the request falls through to. */
        void refused(String key, Exception error) {
            if (key.isEmpty()) {
                return;
            }
            long now = System.nanoTime();
            if (refusals.size() > 100) {
                refusals.values().removeIf(r -> now - r.at() > TimeUnit.SECONDS.toNanos(10));
            }
            refusals.put(key, new Refusal(error, now));
        }

        /** A GET at a socket's path: the reason an upgrade was refused, or 426 for a plain GET. */
        void answerHttp(Context ctx, String path) throws Exception {
            Refusal refusal = ctx.header("Sec-WebSocket-Key").map(refusals::remove).orElse(null);
            if (refusal != null) {
                if (refusal.error() instanceof HttpStatusException http && http.status() == 401) {
                    String challenges = app.authenticators().stream().map(a -> a.challenge()).filter(Objects::nonNull).distinct()
                        .collect(Collectors.joining(", "));
                    if (!challenges.isEmpty()) {
                        ctx.header("WWW-Authenticate", challenges);
                    }
                }
                throw refusal.error();
            }
            ctx.header("Upgrade", "websocket");
            throw new HttpStatusException(426, path + " is a WebSocket. Connect with a WebSocket client, such as"
                + " new WebSocket(\"wss://<host>" + path + "\") in a browser.");
        }

        /** {@code POST /_marlin/socket-ticket}: a single-use ticket for the signed-in caller. */
        void ticket(Context ctx) throws Exception {
            app.access(AccessRule.authenticated()).handle(ctx, () -> {
            });
            Principal caller = Principal.current(ctx).orElseThrow();
            ctx.header("Cache-Control", "no-store");
            ctx.json(Map.of("ticket", tickets.issue(caller), "expiresIn", tickets.lifetime().toSeconds()));
        }

        private static String simple(String source) {
            return source.substring(source.lastIndexOf('.') + 1);
        }
    }

    /** Why an upgrade was refused, and when. */
    record Refusal(Exception error, long at) {
    }
}
