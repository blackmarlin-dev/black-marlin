package dev.blackmarlin.bench.jmh;

import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import java.time.Duration;

/**
 * An engine that opens no socket: it keeps the app's dispatcher, and the benchmarks hand it
 * requests on their own thread. What they measure is Marlin's work per request, without the
 * network or an HTTP parser.
 */
public final class InProcessEngine implements Engine {

    static volatile RequestDispatcher dispatcher;

    @Override
    public String name() {
        return "in-process";
    }

    @Override
    public RunningServer start(ServerOptions options, RequestDispatcher dispatcher) {
        InProcessEngine.dispatcher = dispatcher;
        return new RunningServer() {
            @Override
            public int port() {
                return options.port();
            }

            @Override
            public void stop(Duration grace) {
                InProcessEngine.dispatcher = null;
            }
        };
    }
}
