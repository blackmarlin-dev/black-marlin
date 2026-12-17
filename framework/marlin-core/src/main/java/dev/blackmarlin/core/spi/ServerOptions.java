package dev.blackmarlin.core.spi;

import java.time.Duration;

/**
 * Where and how an engine listens. Port 0 picks a free port. {@code shutdownGrace} is the longest
 * the engine may wait for requests in progress when it stops; engines that fix it at build time
 * read it here, others take it from {@link RunningServer#stop(Duration)}.
 */
public record ServerOptions(String host, int port, Duration shutdownGrace) {
}
