package dev.blackmarlin.server.helidon;

import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.Protocol;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;

/**
 * HTTP engine on Helidon WebServer 4: one virtual thread per request, plain blocking handlers.
 *
 * <p>Helidon only carries bytes here. Routing, JSON, errors and shutdown order stay in Marlin's
 * pipeline, so an app behaves the same on this engine and on {@code marlin-server-jdk}.
 */
public final class HelidonEngine implements Engine {

    @Override
    public String name() {
        return "helidon";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public RunningServer start(ServerOptions options, RequestDispatcher dispatcher) throws IOException {
        // Helidon fixes the grace period when the server is built, so it comes from the options.
        WebServerConfig.Builder builder = WebServer.builder()
            .host(options.host())
            .port(options.port())
            .shutdownHook(false)
            .shutdownGracePeriod(options.shutdownGrace())
            .routing(routing -> routing.any((req, res) -> dispatcher.dispatch(new HelidonExchange(req, res))));
        for (Protocol protocol : options.protocols()) {
            if (!(protocol instanceof HelidonProtocol helidon)) {
                throw new IllegalStateException("The Helidon engine can't serve " + protocol.name() + ". " + protocol.needs());
            }
            helidon.configure(builder);
        }
        WebServer server = builder.build();
        try {
            server.start();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        // Helidon logs a listener that can't bind and stops, instead of throwing.
        if (!server.isRunning() || server.port() < 0) {
            server.stop();
            throw new java.net.BindException("Helidon couldn't listen on " + options.host() + ":" + options.port());
        }
        return new RunningServer() {
            @Override
            public int port() {
                return server.port();
            }

            @Override
            public void stop(Duration grace) {
                server.stop();
            }
        };
    }
}
