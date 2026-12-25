package dev.blackmarlin.tests.allocation;

import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import java.time.Duration;

/** An engine with no socket: the test hands requests to the dispatcher on its own thread. */
public final class InProcessEngine implements Engine {

    static volatile RequestDispatcher dispatcher;

    @Override
    public String name() {
        return "in-process";
    }

    @Override
    public int priority() {
        // Never chosen unless named: the contract tests start whichever engine ranks highest.
        return -100;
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
