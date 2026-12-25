package dev.blackmarlin.bench.jmh;

import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

/** Writing and reading the records the request benchmark uses, through Marlin's JSON entry points. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class JsonBenchmark {

    private final JmhController.Order order = new JmhController.Order(UUID.fromString("7f8c3a52-1b2e-4c4d-9a6e-2f1d0b9c8e01"), "acme", 3);
    private final List<JmhController.Order> orders = java.util.stream.IntStream.range(0, 20)
        .mapToObj(i -> new JmhController.Order(new UUID(0, i), "customer-" + i, i)).toList();
    private final byte[] createOrder =
        "{\"customer\":\"acme\",\"lines\":[{\"sku\":\"A-1\",\"quantity\":2},{\"sku\":\"B-7\",\"quantity\":1}]}"
            .getBytes(StandardCharsets.UTF_8);

    @Benchmark
    public byte[] writeOne() {
        return Json.writeBytes(order);
    }

    @Benchmark
    public byte[] writeTwenty() {
        return Json.writeBytes(orders);
    }

    @Benchmark
    public JmhController.CreateOrder readBody() {
        return Json.read(createOrder, JmhController.CreateOrder.class);
    }
}
