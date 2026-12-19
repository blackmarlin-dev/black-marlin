package dev.blackmarlin.core.spi;

import java.time.Duration;
import java.util.List;

/**
 * Where and how an engine listens. Port 0 picks a free port. {@code shutdownGrace} is the longest
 * the engine may wait for requests in progress when it stops; engines that fix it at build time
 * read it here, others take it from {@link RunningServer#stop(Duration)}. {@code protocols} are
 * what features serve beside HTTP; an engine that can't serve one fails to start.
 */
public record ServerOptions(String host, int port, Duration shutdownGrace, List<Protocol> protocols) {

    public ServerOptions {
        protocols = List.copyOf(protocols);
    }

    public ServerOptions(String host, int port, Duration shutdownGrace) {
        this(host, port, shutdownGrace, List.of());
    }
}
