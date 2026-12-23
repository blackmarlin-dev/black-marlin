package dev.blackmarlin.server.helidon;

import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.Protocol;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import dev.blackmarlin.core.spi.ServerLimits;
import dev.blackmarlin.core.spi.Refusals;
import io.helidon.http.DirectHandler;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.http.Status;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http1.Http1Config;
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

    private static final System.Logger LOG = System.getLogger(HelidonEngine.class.getName());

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
        ServerLimits limits = options.limits();
        HeaderDeadline headerDeadline = new HeaderDeadline(limits.headerTimeout());
        Duration idle = limits.idleTimeout();
        WebServerConfig.Builder builder = WebServer.builder()
            .host(options.host())
            .port(options.port())
            .shutdownHook(false)
            .shutdownGracePeriod(options.shutdownGrace())
            .maxTcpConnections(limits.maxConnections())
            // Only the protocols added here: with a second HTTP/1 found on the classpath, Helidon
            // waits for a new connection's first bytes, without a time limit, to choose between them.
            .protocolsDiscoverServices(false)
            // Request bodies with a Content-Encoding reach Marlin as sent; Marlin decides (ADR 0052).
            .contentEncoding(encoding -> encoding.contentEncodingsDiscoverServices(false)
                .addContentEncoding(new PassThroughEncoding()))
            .idleConnectionTimeout(idle)
            .idleConnectionPeriod(Duration.ofMillis(Math.clamp(idle.toMillis() / 4, 100, 60_000)))
            .addProtocol(Http1Config.builder()
                .maxPrologueLength(limits.maxRequestLine())
                .maxHeadersSize((int) Math.min(Integer.MAX_VALUE, 2L * limits.maxHeaderSize()))
                .addReceiveListener(headerDeadline)
                .build())
            .directHandlers(handlers -> handlers.addHandler(DirectHandler.EventType.BAD_REQUEST, refusals(limits)))
            .routing(routing -> routing.any((req, res) -> {
                if (!headersTooLarge(req, res, limits)) {
                    dispatcher.dispatch(new HelidonExchange(req, res));
                }
            }));
        for (Protocol protocol : options.protocols()) {
            if (!(protocol instanceof HelidonProtocol helidon)) {
                throw new IllegalStateException("The Helidon engine can't serve " + protocol.name() + ". " + protocol.needs());
            }
            helidon.configure(builder);
        }
        // Listeners a protocol added, such as gRPC on its own port, get the same connection limits.
        for (var socket : java.util.Map.copyOf(builder.sockets()).entrySet()) {
            builder.putSocket(socket.getKey(), ListenerConfig.builder(socket.getValue())
                .maxTcpConnections(limits.maxConnections())
                .idleConnectionTimeout(idle)
                .idleConnectionPeriod(Duration.ofMillis(Math.clamp(idle.toMillis() / 4, 100, 60_000)))
                .build());
        }
        if (builder.protocols().size() > 1) {
            LOG.log(System.Logger.Level.INFO, "The app's port serves HTTP and " + options.protocols().getFirst().name()
                + " together, so Helidon waits for a new connection's first bytes without a time limit before"
                + " marlin.server.idle-timeout applies; marlin.server.max-connections still bounds them. Give "
                + options.protocols().getFirst().name() + " a port of its own (marlin.grpc.port) to close silent connections.");
        }
        WebServer server = builder.build();
        try {
            server.start();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        headerDeadline.start();
        // Helidon logs a listener that can't bind and stops, instead of throwing.
        if (!server.isRunning() || server.port() < 0) {
            headerDeadline.stop();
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
                headerDeadline.stop();
                server.stop();
            }
        };
    }

    /** Helidon answers a request line over the limit itself, before Marlin sees it: this logs the setting. */
    private static DirectHandler refusals(ServerLimits limits) {
        DirectHandler fallback = DirectHandler.defaultHandler();
        return (request, event, status, headers, message) -> {
            if (status.code() == 414) {
                Refusals.log(ServerLimits.MAX_REQUEST_LINE, "a request line longer than " + bytes(limits.maxRequestLine()));
            }
            return fallback.handle(request, event, status, headers, message);
        };
    }

    /**
     * Headers over {@code max-header-size} get 431 here. Helidon's own cap sits at twice the limit,
     * because it answers 400 without saying why, so it only refuses what's far over.
     */
    private static boolean headersTooLarge(ServerRequest req, ServerResponse res, ServerLimits limits) {
        long size = 0;
        for (Header header : req.headers()) {
            for (String value : header.allValues()) {
                size += header.name().length() + value.length() + 4;
            }
        }
        if (size <= limits.maxHeaderSize()) {
            return false;
        }
        String limit = bytes(limits.maxHeaderSize());
        Refusals.log(ServerLimits.MAX_HEADER_SIZE, "headers larger than " + limit);
        res.status(Status.create(431, "Request Header Fields Too Large"))
            .header(HeaderNames.CONTENT_TYPE, "application/problem+json")
            .header(HeaderNames.CONNECTION, "close")
            .send("{\"type\":\"about:blank\",\"title\":\"Request Header Fields Too Large\",\"status\":431,"
                + "\"detail\":\"The request headers are larger than " + limit + ".\"}");
        return true;
    }

    private static String bytes(int n) {
        return dev.blackmarlin.core.config.Config.formatSize(n);
    }
}
