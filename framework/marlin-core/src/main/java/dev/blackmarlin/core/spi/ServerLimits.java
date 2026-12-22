package dev.blackmarlin.core.spi;

import dev.blackmarlin.core.config.Config;
import java.time.Duration;

/**
 * What an engine allows a client, from the {@code marlin.server.*} settings. Each engine applies
 * them its own way (ADR 0044); a limit it can't apply is listed at startup.
 *
 * @param maxRequestLine bytes in the method, path, query and version: past it, 414
 * @param maxHeaderSize  bytes in all request headers together: past it, 431
 * @param headerTimeout  the longest a request may take to send its headers, against slow clients
 * @param idleTimeout    how long a keep-alive connection waits for its next request
 * @param maxConnections open connections; more wait or are refused
 */
public record ServerLimits(int maxRequestLine, int maxHeaderSize, Duration headerTimeout, Duration idleTimeout,
                           int maxConnections) {

    public static final String MAX_REQUEST_LINE = "marlin.server.max-request-line";
    public static final String MAX_HEADER_SIZE = "marlin.server.max-header-size";
    public static final String HEADER_TIMEOUT = "marlin.server.header-timeout";
    public static final String IDLE_TIMEOUT = "marlin.server.idle-timeout";
    public static final String MAX_CONNECTIONS = "marlin.server.max-connections";

    /**
     * Tomcat's and Jetty's 8KB for the request line and for the headers; 20 seconds for headers, as
     * Tomcat's connection timeout; 75 seconds idle, longer than the 60 seconds load balancers such
     * as AWS's keep a connection, so the server never closes one the balancer is about to reuse;
     * and Tomcat's 8,192 connections.
     */
    public static final ServerLimits DEFAULTS =
        new ServerLimits(8 * 1024, 8 * 1024, Duration.ofSeconds(20), Duration.ofSeconds(75), 8192);

    public ServerLimits {
        positive(maxRequestLine, MAX_REQUEST_LINE, "8KB");
        positive(maxHeaderSize, MAX_HEADER_SIZE, "8KB");
        positive(headerTimeout, HEADER_TIMEOUT, "20s");
        positive(idleTimeout, IDLE_TIMEOUT, "75s");
        positive(maxConnections, MAX_CONNECTIONS, "8192");
    }

    /** The limits the config sets, each falling back to {@link #DEFAULTS}. */
    public static ServerLimits from(Config config) {
        return new ServerLimits(
            size(config, MAX_REQUEST_LINE, DEFAULTS.maxRequestLine),
            size(config, MAX_HEADER_SIZE, DEFAULTS.maxHeaderSize),
            config.getDuration(HEADER_TIMEOUT, DEFAULTS.headerTimeout),
            config.getDuration(IDLE_TIMEOUT, DEFAULTS.idleTimeout),
            config.getInt(MAX_CONNECTIONS, DEFAULTS.maxConnections));
    }

    private static int size(Config config, String key, int fallback) {
        long bytes = config.getSize(key, fallback);
        if (bytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(key + " is " + Config.formatSize(bytes) + ", more than a server can take."
                + " Set a size such as 8KB or 64KB.");
        }
        return (int) bytes;
    }

    private static void positive(long value, String key, String example) {
        if (value <= 0) {
            throw new IllegalArgumentException(key + " must be above 0, such as " + example + ".");
        }
    }

    private static void positive(Duration value, String key, String example) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(key + " must be a duration above 0, such as " + example + ".");
        }
    }
}
