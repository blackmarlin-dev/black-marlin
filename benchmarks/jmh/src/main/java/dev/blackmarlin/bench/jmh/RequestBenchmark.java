package dev.blackmarlin.bench.jmh;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import dev.blackmarlin.core.spi.RequestDispatcher;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * One request through the whole pipeline, in process: routing, parameter binding, validation,
 * the handler, JSON and the response headers. No socket and no HTTP parsing, so the time is
 * Marlin's own. Run with {@code -prof gc} to see the bytes allocated per request.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class RequestBenchmark {

    private static final byte[] ORDER =
        "{\"customer\":\"acme\",\"lines\":[{\"sku\":\"A-1\",\"quantity\":2},{\"sku\":\"B-7\",\"quantity\":1}]}"
            .getBytes(StandardCharsets.UTF_8);
    private static final byte[] BAD_ORDER = "{\"customer\":\"\",\"lines\":[]}".getBytes(StandardCharsets.UTF_8);
    private static final Map<String, List<String>> JSON = Map.of("content-type", List.of("application/json"),
        "accept", List.of("application/json"));

    /**
     * plaintext: a String; json: a small record; path-param: a UUID from the path; query: a
     * validated int from the query; post-json: a body parsed and validated, 201; invalid-body: a
     * body refused with a problem detail; not-found: no route, 404.
     */
    @Param({"plaintext", "json", "path-param", "query", "post-json", "invalid-body", "not-found"})
    public String scenario;

    private RunningApp app;
    private RequestDispatcher dispatcher;
    private BenchExchange exchange;
    private int expected;

    @Setup(Level.Trial)
    public void start() {
        app = Marlin.create(JmhModule.class, new String[] {"--profile=bench", "--marlin.server.engine=in-process",
            "--marlin.server.port=0"}).listen();
        dispatcher = InProcessEngine.dispatcher;
        exchange = switch (scenario) {
            case "plaintext" -> get("/plaintext", null);
            case "json" -> get("/json", null);
            case "path-param" -> get("/orders/7f8c3a52-1b2e-4c4d-9a6e-2f1d0b9c8e01", null);
            case "query" -> get("/orders", "limit=20");
            case "post-json" -> new BenchExchange("POST", "/orders", null, JSON, ORDER);
            case "invalid-body" -> new BenchExchange("POST", "/orders", null, JSON, BAD_ORDER);
            case "not-found" -> get("/nothing/here", null);
            default -> throw new IllegalArgumentException("unknown scenario " + scenario);
        };
        expected = switch (scenario) {
            case "post-json" -> 201;
            case "invalid-body" -> 400;
            case "not-found" -> 404;
            default -> 200;
        };
        // A benchmark of the wrong answer measures nothing: check it once before measuring.
        dispatcher.dispatch(exchange);
        if (exchange.status != expected) {
            throw new IllegalStateException(scenario + " answered " + exchange.status + ", expected " + expected);
        }
    }

    private static BenchExchange get(String path, String query) {
        return new BenchExchange("GET", path, query, JSON, new byte[0]);
    }

    @TearDown(Level.Trial)
    public void stop() {
        app.stop();
    }

    @Benchmark
    public int request() {
        dispatcher.dispatch(exchange);
        return exchange.status + exchange.length;
    }
}
