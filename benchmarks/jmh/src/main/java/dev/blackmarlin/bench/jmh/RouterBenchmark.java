package dev.blackmarlin.bench.jmh;

import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.Route;
import dev.blackmarlin.core.http.Router;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Finding the route for a request, in an app with {@code routes} routes: ten resources of
 * {@code routes / 10} paths each, half ending in a parameter, as a CRUD app has. The paths asked
 * for are the last resource's, so a router that looks at routes in order looks at all of them.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class RouterBenchmark {

    @Param({"20", "100", "500"})
    public int routes;

    private Router router;
    private String literal;
    private String parameter;

    @Setup
    public void build() {
        router = new Router();
        int perResource = Math.max(2, routes / 10);
        for (int r = 0; r < 10; r++) {
            for (int i = 0; i < perResource; i++) {
                // Even parts are literal paths, odd ones end in a parameter.
                String path = "/resource" + r + "/part" + i + (i % 2 == 0 ? "" : "/{id}");
                router.add(new Route(HttpMethod.GET, path, List.of(), ctx -> { }, "bench", false));
            }
        }
        int lastEven = (perResource - 1) / 2 * 2;
        int lastOdd = perResource % 2 == 0 ? perResource - 1 : perResource - 2;
        literal = "/resource9/part" + lastEven;
        parameter = "/resource9/part" + lastOdd + "/42";
        if (router.match(HttpMethod.GET, literal).isEmpty() || router.match(HttpMethod.GET, parameter).isEmpty()) {
            throw new IllegalStateException("no route for " + literal + " or " + parameter);
        }
    }

    @Benchmark
    public Optional<Router.Match> literalPath() {
        return router.match(HttpMethod.GET, literal);
    }

    @Benchmark
    public Optional<Router.Match> parameterPath() {
        return router.match(HttpMethod.GET, parameter);
    }

    @Benchmark
    public Optional<Router.Match> noRoute() {
        return router.match(HttpMethod.GET, "/nothing/here");
    }
}
