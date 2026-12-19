package dev.blackmarlin.server.helidon;

import dev.blackmarlin.core.spi.Protocol;
import io.helidon.webserver.WebServerConfig;

/**
 * A protocol the Helidon engine serves beside HTTP, such as gRPC (ADR 0037): it adds its routing,
 * or a listener of its own, to the server before it starts.
 */
public interface HelidonProtocol extends Protocol {

    /** Adds the protocol to the server being built. */
    void configure(WebServerConfig.Builder server);
}
