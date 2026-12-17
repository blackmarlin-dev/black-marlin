package dev.blackmarlin.core.spi;

/** Where and how an engine listens. Port 0 picks a free port. */
public record ServerOptions(String host, int port) {
}
