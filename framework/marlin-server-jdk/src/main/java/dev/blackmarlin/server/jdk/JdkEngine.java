package dev.blackmarlin.server.jdk;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Refusals;
import dev.blackmarlin.core.spi.ServerLimits;
import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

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
        ServerLimits limits = options.limits();
        applyOnce(limits);
        HttpServer server = HttpServer.create(new InetSocketAddress(options.host(), options.port()), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        AtomicInteger active = new AtomicInteger();
        server.createContext("/", exchange -> {
            active.incrementAndGet();
            try (exchange) {
                if (refused(exchange, limits)) {
                    return;
                }
                dispatcher.dispatch(new JdkExchange(exchange));
            } finally {
                active.decrementAndGet();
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
                // The JDK server takes whole seconds and returns once the last exchange ends. A client
                // that closes a keep-alive connection just as stopping starts leaves it waiting the
                // whole grace period, though, so watch our own requests and release it with stop(0)
                // when they have finished.
                Thread stopping = Thread.ofVirtual().name("marlin-jdk-stop")
                    .start(() -> server.stop((int) Math.max(0, Math.ceilDiv(grace.toMillis(), 1000))));
                long deadline = System.nanoTime() + grace.toNanos();
                try {
                    while (stopping.isAlive() && active.get() > 0 && System.nanoTime() < deadline) {
                        Thread.sleep(5);
                    }
                    if (stopping.isAlive()) {
                        server.stop(0);
                    }
                    stopping.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                executor.shutdown();
            }
        };
    }

    // ------------------------------------------------------------------ limits (ADR 0044)

    private static final System.Logger LOG = System.getLogger(JdkEngine.class.getName());
    private static ServerLimits applied;

    /**
     * The JDK server reads its limits from system properties once per JVM, when its first server
     * starts. They're set from the first app's settings, unless the JVM was started with them;
     * a later app with other limits is told it runs with the first one's.
     */
    private static synchronized void applyOnce(ServerLimits limits) {
        if (applied != null) {
            if (!applied.equals(limits)) {
                LOG.log(System.Logger.Level.WARNING, "The JDK engine reads its limits once per JVM, so this app runs with"
                    + " the first app's header-timeout, idle-timeout and max-connections. Run one app per JVM, or use"
                    + " marlin-server-helidon.");
            }
            return;
        }
        applied = limits;
        long headerSeconds = Math.max(1, Math.ceilDiv(limits.headerTimeout().toMillis(), 1000));
        long idleSeconds = Math.max(1, Math.ceilDiv(limits.idleTimeout().toMillis(), 1000));
        setIfAbsent("sun.net.httpserver.maxReqTime", headerSeconds);
        setIfAbsent("sun.net.httpserver.timerMillis", Math.clamp(headerSeconds * 1000 / 4, 100, 1000));
        setIfAbsent("sun.net.httpserver.idleInterval", idleSeconds);
        setIfAbsent("sun.net.httpserver.clockTick", Math.clamp(idleSeconds * 1000 / 4, 100, 10_000));
        setIfAbsent("jdk.httpserver.maxConnections", limits.maxConnections());
        // Marlin checks the exact sizes below; this keeps the JDK from reading far more first.
        setIfAbsent("sun.net.httpserver.maxReqHeaderSize", (long) limits.maxRequestLine() + limits.maxHeaderSize() + 1024);
    }

    private static void setIfAbsent(String property, long value) {
        if (System.getProperty(property) == null) {
            System.setProperty(property, Long.toString(value));
        }
    }

    /**
     * Refuses what the JDK server lets through but Helidon doesn't: a request line or headers over
     * the limits, an HTTP version other than 1.0 and 1.1, and a Content-Length that isn't digits.
     */
    static boolean refused(HttpExchange exchange, ServerLimits limits) throws IOException {
        String protocol = exchange.getProtocol();
        if (!"HTTP/1.1".equals(protocol) && !"HTTP/1.0".equals(protocol)) {
            return refuse(exchange, 505, "HTTP Version Not Supported", "Marlin serves HTTP/1.0 and HTTP/1.1, not " + protocol + ".");
        }
        int line = exchange.getRequestMethod().length() + exchange.getRequestURI().toString().length() + protocol.length() + 2;
        if (line > limits.maxRequestLine()) {
            String limit = Config.formatSize(limits.maxRequestLine());
            Refusals.log(ServerLimits.MAX_REQUEST_LINE, "a request line longer than " + limit);
            return refuse(exchange, 414, "URI Too Long", "The request line is longer than " + limit + ".");
        }
        long size = 0;
        for (Map.Entry<String, List<String>> header : exchange.getRequestHeaders().entrySet()) {
            for (String value : header.getValue()) {
                size += header.getKey().length() + value.length() + 4;
            }
        }
        if (size > limits.maxHeaderSize()) {
            String limit = Config.formatSize(limits.maxHeaderSize());
            Refusals.log(ServerLimits.MAX_HEADER_SIZE, "headers larger than " + limit);
            return refuse(exchange, 431, "Request Header Fields Too Large", "The request headers are larger than " + limit + ".");
        }
        List<String> lengths = exchange.getRequestHeaders().get("Content-Length");
        if (lengths != null && (lengths.size() > 1 || !lengths.getFirst().strip().matches("[0-9]{1,18}"))) {
            return refuse(exchange, 400, "Bad Request", "Content-Length must be one number of bytes.");
        }
        return false;
    }

    private static boolean refuse(HttpExchange exchange, int status, String title, String detail) throws IOException {
        byte[] body = ("{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status
            + ",\"detail\":\"" + detail.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
        exchange.getResponseHeaders().set("Connection", "close");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        return true;
    }
}
