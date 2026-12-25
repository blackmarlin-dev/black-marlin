package dev.blackmarlin.tests.allocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import dev.blackmarlin.core.spi.RequestDispatcher;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Bytes allocated per request, against a recorded baseline (ADR 0046). Each request goes through
 * the whole pipeline in process, on this thread, so {@code getCurrentThreadAllocatedBytes} sees all
 * of Marlin's work and nothing of a socket's. Growth past the margin fails, so it's seen in review;
 * a change that means to allocate more updates the baseline in the same commit and says why.
 */
class AllocationTest {

    private static final Path BASELINE = Path.of("src/test/resources/allocation-baseline.properties");
    /** Warm enough for the JIT to settle, so escape analysis has done what it will. */
    private static final int WARMUP = 30_000;
    private static final int MEASURED = 5_000;
    /** Allowed growth: 10%, and at least 256 bytes, since small requests vary by a few objects. */
    private static final double MARGIN = 0.10;
    private static final long MIN_MARGIN = 256;

    private static final byte[] ORDER =
        "{\"customer\":\"acme\",\"lines\":[{\"sku\":\"A-1\",\"quantity\":2},{\"sku\":\"B-7\",\"quantity\":1}]}"
            .getBytes(StandardCharsets.UTF_8);

    private static RunningApp app;
    private static RequestDispatcher dispatcher;

    @BeforeAll
    static void start() {
        app = Marlin.create(AllocationModule.class, new String[] {"--marlin.server.engine=in-process",
            "--marlin.server.port=0", "--marlin.log.level=warn", "--marlin.dev.enabled=false"}).listen();
        dispatcher = InProcessEngine.dispatcher;
    }

    @AfterAll
    static void stop() {
        app.stop();
    }

    private record Scenario(String name, Request request, int status) {
    }

    private static List<Scenario> scenarios() {
        byte[] none = new byte[0];
        return List.of(
            new Scenario("plaintext", new Request("GET", "/plaintext", null, none), 200),
            new Scenario("json", new Request("GET", "/json", null, none), 200),
            new Scenario("path-param", new Request("GET", "/orders/7f8c3a52-1b2e-4c4d-9a6e-2f1d0b9c8e01", null, none), 200),
            new Scenario("query", new Request("GET", "/orders", "limit=20", none), 200),
            new Scenario("post-json", new Request("POST", "/orders", null, ORDER), 201),
            new Scenario("invalid-body", new Request("POST", "/orders", null,
                "{\"customer\":\"\",\"lines\":[]}".getBytes(StandardCharsets.UTF_8)), 400),
            new Scenario("not-found", new Request("GET", "/nothing/here", null, none), 404));
    }

    private static long perRequest(Request request) {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < MEASURED; i++) {
            dispatcher.dispatch(request);
        }
        return (threads.getCurrentThreadAllocatedBytes() - before) / MEASURED;
    }

    @Test
    void requestsAllocateNoMoreThanTheBaseline() throws IOException {
        Map<String, Long> measured = new LinkedHashMap<>();
        for (Scenario s : scenarios()) {
            dispatcher.dispatch(s.request());
            assertEquals(s.status(), s.request().status, s.name() + " answered the wrong status, so its allocation means nothing");
            for (int i = 0; i < WARMUP; i++) {
                dispatcher.dispatch(s.request());
            }
            measured.put(s.name(), perRequest(s.request()));
        }
        if (!System.getenv().getOrDefault("MARLIN_ALLOCATION_RECORD", "").isEmpty()) {
            record(measured);
            return;
        }
        Properties baseline = new Properties();
        try (var in = Files.newInputStream(BASELINE)) {
            baseline.load(in);
        }
        List<String> grown = new ArrayList<>();
        List<String> report = new ArrayList<>();
        measured.forEach((name, bytes) -> {
            long allowed = Long.parseLong(baseline.getProperty(name, "-1"));
            report.add(String.format("  %-13s %,7d B/request (baseline %,d)", name, bytes, allowed));
            if (allowed < 0) {
                grown.add(name + " has no baseline");
            } else if (bytes > allowed + Math.max(MIN_MARGIN, (long) (allowed * MARGIN))) {
                grown.add(String.format("%s allocates %,d bytes per request, up from %,d", name, bytes, allowed));
            }
        });
        System.out.println("Bytes allocated per request:\n" + String.join("\n", report));
        assertTrue(grown.isEmpty(), String.join("; ", grown) + ". Find what allocates more (benchmarks/PROFILING.md), or if"
            + " it's meant to, run MARLIN_ALLOCATION_RECORD=1 ./gradlew :tests:engines:test --tests '*AllocationTest' and commit"
            + " the new baseline with the reason.");
    }

    private static void record(Map<String, Long> measured) throws IOException {
        StringBuilder out = new StringBuilder("""
            # Bytes allocated per request by AllocationTest (ADR 0046), in process on one thread.
            # Written by MARLIN_ALLOCATION_RECORD=1 ./gradlew :tests:engines:test --tests '*AllocationTest'.
            # Commit a change here with the reason: what allocates more or less, and why.
            """);
        measured.forEach((name, bytes) -> out.append(name).append('=').append(bytes).append('\n'));
        Files.writeString(BASELINE, out);
        System.out.println("Wrote " + BASELINE.toAbsolutePath() + ":\n" + out);
    }
}
