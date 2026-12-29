package dev.blackmarlin.sockets;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import io.helidon.common.buffers.BufferData;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.HttpPrologue;
import io.helidon.websocket.WsListener;
import io.helidon.websocket.WsSession;
import io.helidon.websocket.WsUpgradeException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * One connection as Helidon sees it, from the upgrade request to the close. The upgrade runs
 * Marlin's checks; a refusal falls through to the HTTP route at the same path, which answers
 * with the reason (see {@link SocketsFeature}).
 */
final class SocketListener implements WsListener {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.sockets");

    private final SocketEndpoint endpoint;
    private final SocketsFeature.Runtime runtime;
    private SocketExchange exchange;
    private Principal caller;
    private dev.blackmarlin.core.tracing.TraceContext trace;
    private volatile Connection connection;

    SocketListener(SocketEndpoint endpoint, SocketsFeature.Runtime runtime) {
        this.endpoint = endpoint;
        this.runtime = runtime;
    }

    @Override
    public Optional<Headers> onHttpUpgrade(HttpPrologue prologue, Headers headers) throws WsUpgradeException {
        SocketUpgrader.Handshake handshake = SocketUpgrader.HANDSHAKE.isBound() ? SocketUpgrader.HANDSHAKE.get() : null;
        Map<String, List<String>> all = new LinkedHashMap<>();
        for (Header header : headers) {
            all.computeIfAbsent(header.name().toLowerCase(Locale.ROOT), n -> new ArrayList<>()).addAll(header.allValues());
        }
        String query = prologue.query().rawValue();
        exchange = new SocketExchange(prologue.uriPath().rawPath(), query == null || query.isEmpty() ? null : query, all,
            handshake == null ? "" : handshake.remote());
        try {
            caller = runtime.app().call(exchange, () -> {
                Context ctx = Context.current();
                trace = ctx.trace();
                return runtime.admit(endpoint, ctx);
            });
        } catch (Exception e) {
            runtime.refused(headers.first(HeaderNames.create("Sec-WebSocket-Key")).orElse(""), e);
            throw new WsUpgradeException("Refused: " + e.getMessage());
        }
        if (handshake != null) {
            handshake.listener(this);
        }
        return Optional.empty();
    }

    @Override
    public void onOpen(WsSession session) {
        Connection opened = new Connection(endpoint, runtime, exchange.traced(trace), caller, session);
        connection = opened;
        opened.start();
    }

    @Override
    public void onMessage(WsSession session, String text, boolean last) {
        connection.receiveText(text, last);
    }

    @Override
    public void onMessage(WsSession session, BufferData buffer, boolean last) {
        connection.receiveBinary(buffer, last);
    }

    @Override
    public void onPing(WsSession session, BufferData buffer) {
        connection.seen();
        session.pong(buffer);
    }

    @Override
    public void onPong(WsSession session, BufferData buffer) {
        connection.seen();
    }

    @Override
    public void onClose(WsSession session, int status, String reason) {
        Connection c = connection;
        if (c != null) {
            c.closedByClient(status, reason);
        }
    }

    @Override
    public void onError(WsSession session, Throwable t) {
        LOG.log(System.Logger.Level.DEBUG, "A connection to " + endpoint.path() + " failed", t);
    }

    /** The connection is over, however it ended: {@code reason} is a close Helidon sent itself, or 1006. */
    void ended(CloseReason reason) {
        Connection c = connection;
        if (c != null) {
            c.ended(reason);
        }
    }
}
