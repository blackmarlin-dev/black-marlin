package dev.blackmarlin.sockets;

import dev.blackmarlin.server.helidon.HelidonProtocol;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.websocket.WsConfig;
import io.helidon.webserver.websocket.WsRouting;

/** The app's sockets, handed to the Helidon engine: their routes, and Marlin's upgrade on the app's port. */
final class SocketProtocol implements HelidonProtocol {

    private final WsRouting.Builder routing;
    private final int maxMessageSize;

    SocketProtocol(WsRouting.Builder routing, int maxMessageSize) {
        this.routing = routing;
        this.maxMessageSize = maxMessageSize;
    }

    @Override
    public String name() {
        return "WebSockets";
    }

    @Override
    public String needs() {
        return "WebSockets run on the Helidon engine, which marlin-sockets brings: remove marlin.server.engine: jdk from the"
            + " configuration.";
    }

    @Override
    public void configure(WebServerConfig.Builder server) {
        // A frame can't be larger than a message; a message in several frames is checked as it grows.
        server.addProtocol(new SocketProtocolConfig(WsConfig.builder().maxFrameLength(maxMessageSize).build()));
        server.addRouting(routing);
    }
}
