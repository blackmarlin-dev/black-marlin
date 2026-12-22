package dev.blackmarlin.core.spi;

import java.time.Duration;
import java.util.List;

/**
 * Where and how an engine listens. Port 0 picks a free port. {@code shutdownGrace} is the longest
 * the engine may wait for requests in progress when it stops; engines that fix it at build time
 * read it here, others take it from {@link RunningServer#stop(Duration)}. {@code protocols} are
 * what features serve beside HTTP; an engine that can't serve one fails to start. {@code limits}
 * are what a client may send and how long it may take (ADR 0044).
 */
public record ServerOptions(String host, int port, Duration shutdownGrace, List<Protocol> protocols, ServerLimits limits) {

    public ServerOptions {
        protocols = List.copyOf(protocols);
        java.util.Objects.requireNonNull(limits, "limits");
    }

    public ServerOptions(String host, int port, Duration shutdownGrace, List<Protocol> protocols) {
        this(host, port, shutdownGrace, protocols, ServerLimits.DEFAULTS);
    }

    public ServerOptions(String host, int port, Duration shutdownGrace) {
        this(host, port, shutdownGrace, List.of());
    }
}
