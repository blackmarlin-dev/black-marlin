package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Exchange;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpPipelineTest {

    /** Without marlin-logging, System.Logger goes to java.util.logging; capture it there. */
    private final List<String> requestLines = new ArrayList<>();
    private final Logger requests = Logger.getLogger("dev.blackmarlin.requests");
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            requestLines.add(record.getMessage());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void captureRequestLog() {
        requests.addHandler(capture);
    }

    @AfterEach
    void stopCapturing() {
        requests.removeHandler(capture);
    }

    private static final class FakeExchange implements Exchange {
        private final String method;
        private final String path;
        private final Map<String, String> requestHeaders;
        int status;
        Map<String, String> headers;

        FakeExchange(String method, String path, Map<String, String> requestHeaders) {
            this.method = method;
            this.path = path;
            this.requestHeaders = requestHeaders;
        }

        @Override
        public String method() {
            return method;
        }

        @Override
        public String rawPath() {
            return path;
        }

        @Override
        public String rawQuery() {
            return null;
        }

        @Override
        public List<String> header(String name) {
            String value = requestHeaders.get(name);
            return value == null ? List.of() : List.of(value);
        }

        @Override
        public byte[] body() {
            return new byte[0];
        }

        @Override
        public String remoteAddress() {
            return "127.0.0.1";
        }

        @Override
        public void respond(int status, Map<String, String> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
        }
    }

    private static HttpPipeline pipeline(Middleware... global) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/ok", List.of(), ctx -> ctx.text("ok"), "test", false));
        router.add(new Route(HttpMethod.GET, "/boom", List.of(), ctx -> {
            throw new IllegalStateException("boom");
        }, "test", false));
        router.add(new Route(HttpMethod.GET, "/missing", List.of(), ctx -> {
            throw HttpStatusException.notFound("Order 7 not found");
        }, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), new String[0], Map.of(),
            HttpPipelineTest.class.getClassLoader());
        return new HttpPipeline(router, List.of(global), null, config, false);
    }

    private static FakeExchange get(HttpPipeline pipeline, String path, Map<String, String> headers) {
        FakeExchange exchange = new FakeExchange("GET", path, headers);
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void theRequestLogShowsTheStatusTheClientGot() {
        HttpPipeline pipeline = pipeline(Middlewares.requestLogger());
        get(pipeline, "/ok", Map.of());
        get(pipeline, "/boom", Map.of());
        get(pipeline, "/missing", Map.of());

        assertEquals(3, requestLines.size(), requestLines.toString());
        assertTrue(requestLines.get(0).startsWith("GET /ok -> 200 ("), requestLines.get(0));
        assertTrue(requestLines.get(1).startsWith("GET /boom -> 500 ("), "a thrown error is logged as 500, not 200: "
            + requestLines.get(1));
        assertTrue(requestLines.get(2).endsWith("ms): Order 7 not found"), requestLines.get(2));
    }

    @Test
    void requestsAreOnlyLoggedWithTheMiddleware() {
        get(pipeline(), "/ok", Map.of());
        assertEquals(List.of(), requestLines);
    }

    @Test
    void everyResponseCarriesARequestId() {
        FakeExchange generated = get(pipeline(), "/ok", Map.of());
        assertTrue(generated.headers.get("X-Request-Id").matches("[0-9a-f]{8}"), generated.headers.toString());

        FakeExchange forwarded = get(pipeline(), "/boom", Map.of("X-Request-Id", "edge-42.a"));
        assertEquals("edge-42.a", forwarded.headers.get("X-Request-Id"), "an upstream id is kept, even on errors");

        FakeExchange unsafe = get(pipeline(), "/ok", Map.of("X-Request-Id", "bad id\r\nX-Injected: 1"));
        assertTrue(unsafe.headers.get("X-Request-Id").matches("[0-9a-f]{8}"), "an id that isn't plausible is replaced");
    }
}
