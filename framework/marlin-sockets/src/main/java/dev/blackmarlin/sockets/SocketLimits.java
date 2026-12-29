package dev.blackmarlin.sockets;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.time.Duration;

/**
 * Each connection's limits, from {@code marlin.sockets.*}.
 *
 * @param maxMessageSize       the largest message a client may send, in bytes ({@code max-message-size}, 64KB)
 * @param sendQueue            messages waiting to be written before a slow client is closed with 1013 ({@code send-queue}, 256)
 * @param maxMessagesPerSecond messages a client may send each second before it's closed with 1008
 *                             ({@code max-messages-per-second}, 50)
 * @param pingInterval         how often the server pings, to notice clients that are gone ({@code ping-interval}, 30s)
 * @param idleTimeout          how long a connection may send and receive nothing before it's closed ({@code idle-timeout}, 30m)
 * @param ticketLifetime       how long a ticket from {@code POST /_marlin/socket-ticket} is good for ({@code ticket-lifetime}, 30s)
 * @param presenceGrace        how long a member of a {@link Presence} room may be gone before the others are told it
 *                             left ({@code presence.grace}, 5s)
 */
record SocketLimits(int maxMessageSize, int sendQueue, int maxMessagesPerSecond, Duration pingInterval, Duration idleTimeout,
                    Duration ticketLifetime, Duration presenceGrace) {

    static SocketLimits from(Config config) {
        long size = config.getSize("marlin.sockets.max-message-size", 64L * 1024);
        if (size < 1 || size > 16L * 1024 * 1024) {
            throw new ConfigException("marlin.sockets.max-message-size is " + size + " bytes. Use a size from 1 byte to 16MB,"
                + " such as 64KB; send larger things over HTTP.");
        }
        int queue = config.getInt("marlin.sockets.send-queue", 256);
        if (queue < 1) {
            throw new ConfigException("marlin.sockets.send-queue is " + queue + ". Use 1 or more messages, such as 256.");
        }
        int rate = config.getInt("marlin.sockets.max-messages-per-second", 50);
        if (rate < 1) {
            throw new ConfigException("marlin.sockets.max-messages-per-second is " + rate + ". Use 1 or more, such as 50.");
        }
        Duration ping = config.getDuration("marlin.sockets.ping-interval", Duration.ofSeconds(30));
        Duration serverIdle = config.getDuration("marlin.server.idle-timeout", Duration.ofSeconds(75));
        if (ping.isNegative() || ping.isZero() || ping.compareTo(serverIdle) >= 0) {
            throw new ConfigException("marlin.sockets.ping-interval is " + dev.blackmarlin.core.spi.Refusals.format(ping) + ", but it must be"
                + " positive and shorter than marlin.server.idle-timeout (" + dev.blackmarlin.core.spi.Refusals.format(serverIdle) + "), or quiet"
                + " clients are disconnected before they're pinged. Use one such as 30s.");
        }
        Duration idle = config.getDuration("marlin.sockets.idle-timeout", Duration.ofMinutes(30));
        if (idle.isNegative() || idle.isZero()) {
            throw new ConfigException("marlin.sockets.idle-timeout is " + dev.blackmarlin.core.spi.Refusals.format(idle) + ". Use a positive"
                + " duration, such as 30m.");
        }
        Duration ticket = config.getDuration("marlin.sockets.ticket-lifetime", Duration.ofSeconds(30));
        if (ticket.isNegative() || ticket.isZero() || ticket.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new ConfigException("marlin.sockets.ticket-lifetime is " + dev.blackmarlin.core.spi.Refusals.format(ticket) + ". Use up to 5m,"
                + " such as 30s: a ticket is for connecting right away, and a short life keeps it useless in logs.");
        }
        Duration grace = config.getDuration("marlin.sockets.presence.grace", Duration.ofSeconds(5));
        if (grace.isNegative() || grace.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new ConfigException("marlin.sockets.presence.grace is " + dev.blackmarlin.core.spi.Refusals.format(grace)
                + ". Use 0s to 1m, such as 5s: long enough for a page to reload, short enough that people who left are"
                + " soon shown as gone.");
        }
        return new SocketLimits((int) size, queue, rate, ping, idle, ticket, grace);
    }
}
