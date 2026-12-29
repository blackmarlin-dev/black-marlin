package dev.blackmarlin.sockets;

import io.helidon.webserver.spi.ProtocolConfig;
import io.helidon.webserver.websocket.WsConfig;

/**
 * Asks Helidon's HTTP/1 connections for Marlin's WebSocket upgrade ({@link SocketUpgradeProvider}),
 * with frames up to the largest message a client may send.
 */
record SocketProtocolConfig(WsConfig ws) implements ProtocolConfig {

    static final String TYPE = "marlin-websocket";

    @Override
    public String name() {
        return TYPE;
    }

    @Override
    public String type() {
        return TYPE;
    }
}
