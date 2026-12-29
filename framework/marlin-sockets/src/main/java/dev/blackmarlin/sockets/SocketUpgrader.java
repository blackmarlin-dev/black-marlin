package dev.blackmarlin.sockets;

import io.helidon.http.Headers;
import io.helidon.http.HttpPrologue;
import io.helidon.http.WritableHeaders;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.spi.ServerConnection;
import io.helidon.webserver.websocket.WsConfig;
import io.helidon.webserver.websocket.WsUpgrader;
import io.helidon.websocket.WsCloseException;
import java.net.InetSocketAddress;
import java.time.Duration;

/**
 * Helidon's WebSocket upgrade, with two changes. A refused upgrade isn't answered here: it falls
 * through to the app's HTTP route at the same path, so the client gets the reason as a problem
 * document (401, 403 or 400) instead of a bare 400. And the {@code Origin} check is Marlin's, in
 * {@link SocketsFeature}, against the app's CORS origins.
 */
final class SocketUpgrader extends WsUpgrader {

    /** What the upgrade learns, from the connection and from the listener Helidon creates. */
    static final class Handshake {
        private final String remote;
        private SocketListener listener;

        Handshake(String remote) {
            this.remote = remote;
        }

        String remote() {
            return remote;
        }

        void listener(SocketListener listener) {
            this.listener = listener;
        }
    }

    static final ScopedValue<Handshake> HANDSHAKE = ScopedValue.newInstance();

    SocketUpgrader(WsConfig config) {
        super(config);
    }

    @Override
    public ServerConnection upgrade(ConnectionContext ctx, HttpPrologue prologue, WritableHeaders<?> headers) {
        Handshake handshake = new Handshake(ctx.remotePeer().address() instanceof InetSocketAddress inet
            && inet.getAddress() != null ? inet.getAddress().getHostAddress() : "");
        ServerConnection upgraded = ScopedValue.where(HANDSHAKE, handshake).call(() -> super.upgrade(ctx, prologue, headers));
        SocketListener listener = handshake.listener;
        return upgraded == null || listener == null ? upgraded : new Ending(upgraded, listener);
    }

    @Override
    protected void validateOrigin(Headers headers, String origin) {
        // Marlin checks it when the listener runs the socket's checks.
    }

    /** The upgraded connection, which tells its listener when it ends, however it ends. */
    private record Ending(ServerConnection connection, SocketListener listener) implements ServerConnection {

        @Override
        public void handle(Limit limit) throws InterruptedException {
            CloseReason reason = new CloseReason(CloseReason.DROPPED, "");
            try {
                connection.handle(limit);
            } catch (RuntimeException e) {
                // Helidon closes a connection itself for a frame it won't read, such as one over the
                // size limit, and says so only in the exception that ends the connection.
                for (Throwable t = e; t != null; t = t.getCause()) {
                    if (t instanceof WsCloseException close) {
                        reason = new CloseReason(close.closeCode(), close.getMessage());
                        break;
                    }
                }
                throw e;
            } finally {
                listener.ended(reason);
            }
        }

        @Override
        public Duration idleTime() {
            return connection.idleTime();
        }

        @Override
        public void close(boolean interrupt) {
            connection.close(interrupt);
        }
    }
}
