package dev.blackmarlin.server.jdk;

import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HTTP engine on the JDK's built-in server, with one virtual thread per request.
 *
 * <p>It keeps the 0.x skeleton dependency-free. The engine spike (Helidon WebServer vs Netty)
 * picks the v1 engine; this one stays as a zero-dependency option for tests and tiny services.
 */
public final class JdkEngine implements Engine {

    @Override
    public String name() {
        return "jdk";
    }

    @Override
    public RunningServer start(ServerOptions options, RequestDispatcher dispatcher) throws IOException {
        if (!options.protocols().isEmpty()) {
            var protocol = options.protocols().getFirst();
            throw new IllegalStateException("The JDK engine serves HTTP/1.1 only, so it can't serve " + protocol.name() + ". "
                + protocol.needs());
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(options.host(), options.port()), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try (exchange) {
                dispatcher.dispatch(new JdkExchange(exchange));
            }
        });
        server.start();
        return new RunningServer() {
            @Override
            public int port() {
                return server.getAddress().getPort();
            }

            @Override
            public void stop(Duration grace) {
                // The JDK server takes whole seconds and returns as soon as the last exchange ends.
                server.stop((int) Math.max(0, Math.ceilDiv(grace.toMillis(), 1000)));
                executor.shutdown();
            }
        };
    }
}
