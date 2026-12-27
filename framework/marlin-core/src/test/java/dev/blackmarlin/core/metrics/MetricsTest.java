package dev.blackmarlin.core.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MetricsTest {

    @Test
    void theSameNameAndTagsGiveTheSameInstrument() {
        Metrics metrics = new Metrics(100);
        Counter a = metrics.counter("shop.orders", "Orders", "plan", "pro");
        assertSame(a, metrics.counter("shop.orders", "Orders", "plan", "pro"));
        a.increment();
        a.add(2);
        metrics.counter("shop.orders", "Orders", "plan", "free").increment();
        List<MetricFamily.Series> series = metrics.series("shop.orders");
        assertEquals(List.of(Map.of("plan", "free"), Map.of("plan", "pro")), series.stream().map(MetricFamily.Series::tags).toList());
        assertEquals(List.of(1.0, 3.0), series.stream().map(MetricFamily.Series::value).toList());
    }

    @Test
    void timersEstimatePercentilesFromTheirBuckets() {
        Timer timer = new Metrics(100).timer("shop.checkout", "Checkouts");
        for (int i = 0; i < 90; i++) {
            timer.record(Duration.ofMillis(3));            // the 2.5–5 ms bucket
        }
        for (int i = 0; i < 10; i++) {
            timer.record(Duration.ofMillis(400));          // the 250–500 ms bucket
        }
        Timer.Snapshot s = timer.snapshot();
        assertEquals(100, s.count());
        assertEquals(4.27, s.sumSeconds(), 1e-9);
        double p50 = s.percentile(0.5);
        assertTrue(p50 > 0.0025 && p50 <= 0.005, "p50 " + p50);
        double p99 = s.percentile(0.99);
        assertTrue(p99 > 0.25 && p99 <= 0.5, "p99 " + p99);

        timer.record(Duration.ofMinutes(5));
        assertEquals(60, timer.snapshot().percentile(1), 1e-9, "slower than the last bound counts as 60 s");
        Timer.Snapshot window = timer.snapshot().minus(s);
        assertEquals(1, window.count());
        assertEquals(0, new Metrics(1).timer("x.y", "").snapshot().percentile(0.5));
    }

    @Test
    void gaugesAreReadWhenCollectedAndFailuresReadAsNaN() {
        Metrics metrics = new Metrics(100);
        int[] value = {1};
        metrics.gauge("pool.size", "Size", "", () -> value[0]);
        value[0] = 7;
        assertEquals(7.0, metrics.series("pool.size").getFirst().value());
        metrics.gauge("pool.size", "Size", "", () -> {
            throw new IllegalStateException("closed");
        });
        assertTrue(Double.isNaN(metrics.series("pool.size").getFirst().value()));
    }

    @Test
    void tooManyTagValuesFoldIntoOther() {
        Metrics metrics = new Metrics(3);
        for (int i = 0; i < 10; i++) {
            metrics.counter("http.hits", "Hits", "path", "/orders/" + i).increment();
        }
        List<MetricFamily.Series> series = metrics.series("http.hits");
        assertEquals(4, series.size());
        assertEquals(7.0, series.stream().filter(s -> s.tags().get("path").equals(Metrics.OTHER)).findFirst().orElseThrow().value());
    }

    @Test
    void mistakesNameTheFix() {
        Metrics metrics = new Metrics(10);
        assertEquals("The metric name 'Shop-Orders' isn't allowed. Use dotted lower-case words, such as shop.orders.placed.",
            assertThrows(IllegalArgumentException.class, () -> metrics.counter("Shop-Orders", "")).getMessage());
        metrics.counter("shop.orders", "", "plan", "pro");
        assertEquals("Metric shop.orders has tags [plan], but was used with [region]. Use the same tag names, in the same order,"
            + " every time.", assertThrows(IllegalArgumentException.class, () -> metrics.counter("shop.orders", "", "region", "eu")).getMessage());
        assertEquals("Metric shop.orders is already a counter. Give the timer another name.",
            assertThrows(IllegalArgumentException.class, () -> metrics.timer("shop.orders", "", "plan", "pro")).getMessage());
        assertEquals("Tags for metric shop.refunds come in name and value pairs, but 1 string was given: [plan]. Give each tag"
            + " name a value, such as \"plan\", \"pro\".",
            assertThrows(IllegalArgumentException.class, () -> metrics.counter("shop.refunds", "", "plan")).getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> metrics.counter("shop.refunds", "", "plan", "pro", "eu"))
            .getMessage().contains("but 3 strings were given: [plan, pro, eu]."));
        assertEquals("A counter only goes up; use a gauge for a value that can fall.",
            assertThrows(IllegalArgumentException.class, () -> metrics.counter("shop.orders", "", "plan", "pro").add(-1)).getMessage());
    }
}
