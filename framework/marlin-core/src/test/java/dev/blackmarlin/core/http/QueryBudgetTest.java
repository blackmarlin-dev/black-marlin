package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.query.QueryLog;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @QueryBudget at runtime: each request's statements are counted, and going over depends on the profile. */
class QueryBudgetTest {

    private final List<CompletedRequest> completed = new ArrayList<>();

    /** A route that "runs" {@code statements} queries, with a budget of 2, under {@code args}. */
    private HttpPipeline pipeline(int statements, String... args) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/orders", List.of(), List.of(new QueryBudgetInterceptor(2, "GET /orders")),
            ctx -> {
                for (int i = 0; i < statements; i++) {
                    QueryLog.record("select * from customers where id = ?", 1_000, 1);
                }
                ctx.json(Map.of("ok", true));
            }, "test", false));
        Config config = Config.load(withProfiles(), args, Map.of(), getClass().getClassLoader());
        return new HttpPipeline(router, List.of(), List.of(), null, config, false).observe(completed::add);
    }

    /** A working folder with empty dev and test profiles, so --profile can name them. */
    private static Path withProfiles() {
        try {
            Path dir = java.nio.file.Files.createTempDirectory("marlin-budget");
            Path config = java.nio.file.Files.createDirectories(dir.resolve("config"));
            java.nio.file.Files.writeString(config.resolve("application-dev.yml"), "marlin: {}\n");
            java.nio.file.Files.writeString(config.resolve("application-test.yml"), "marlin: {}\n");
            return dir;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static FakeExchange get(HttpPipeline pipeline) {
        FakeExchange exchange = new FakeExchange("GET", "/orders", Map.of(), "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void withinTheBudgetNothingHappens() {
        assertEquals(200, get(pipeline(2, "--marlin.query-budget.on-exceeded=fail")).status);
        assertEquals(2, completed.getFirst().queries().count(), "observers see the request's statements");
    }

    @Test
    void failAnswers500WithTheRepeatedStatement() {
        FakeExchange over = get(pipeline(3, "--marlin.query-budget.on-exceeded=fail"));
        assertEquals(500, over.status);
        assertTrue(over.bodyText().contains("GET /orders ran 3 SQL statements, over its @QueryBudget(2). This one ran 3 times:"
            + " select * from customers where id = ?. A query per row is usually a loop"), over.bodyText());
        assertEquals(500, completed.getFirst().status());
    }

    @Test
    void warnAndLogKeepTheResponse() {
        assertEquals(200, get(pipeline(5, "--marlin.query-budget.on-exceeded=warn")).status);
        assertEquals(200, get(pipeline(5, "--marlin.query-budget.on-exceeded=log")).status);
    }

    @Test
    void theProfileChoosesWhenNothingIsSet() {
        assertEquals(500, get(pipeline(3, "--profile=test")).status, "tests fail");
        assertEquals(200, get(pipeline(3, "--profile=dev")).status, "dev warns");
        assertEquals(200, get(pipeline(3)).status, "production logs");
    }

    @Test
    void captureCountsNestedWorkInTheSurroundingLogToo() throws Exception {
        QueryLog outer = QueryLog.capture(() -> {
            QueryLog.record("select 1", 10, 1);
            QueryLog inner = QueryLog.capture(() -> QueryLog.record("select 2", 10, -1));
            assertEquals(1, inner.count());
            assertTrue(inner.statements().getFirst().failed());
        });
        assertEquals(2, outer.count());
        QueryLog carried = QueryLog.capture(() -> {
            // Wrapped where the log is bound, then run on a thread that doesn't inherit it.
            java.util.concurrent.Callable<Object> task = QueryLog.carry(() -> {
                QueryLog.record("select 3", 10, 1);
                return null;
            });
            try {
                Thread.ofVirtual().start(() -> {
                    try {
                        task.call();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).join();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(1, carried.count(), "work handed to another thread is still counted");
        QueryLog.record("select outside", 10, 1);   // no log bound: ignored
    }
}
