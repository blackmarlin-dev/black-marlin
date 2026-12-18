package dev.blackmarlin.bench.data;

import dev.blackmarlin.bench.data.jdbc.JdbcStore;
import dev.blackmarlin.bench.data.jpa.JpaStore;
import dev.blackmarlin.bench.data.marlin.MarlinStore;
import java.util.UUID;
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
 * The same operations on each stack, one caller at a time, against the same Postgres. Reported as
 * average time per operation, which includes the round trips to the database.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class DataBenchmark {

    /** marlin: generated repository. jdbc: hand-written SQL on Db. jpa: Spring Data JPA on Hibernate. */
    @Param({"marlin", "jdbc", "jpa"})
    public String stack;

    private Store store;
    private UUID[] ids;
    private int next;

    @Setup(Level.Trial)
    public void setUp() {
        Database.prepare();
        ids = Database.sampleIds(10_000);
        store = switch (stack) {
            case "marlin" -> new MarlinStore();
            case "jdbc" -> new JdbcStore();
            case "jpa" -> new JpaStore();
            default -> throw new IllegalArgumentException("Unknown stack " + stack + ": use marlin, jdbc or jpa.");
        };
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        store.close();
    }

    private UUID nextId() {
        UUID id = ids[next];
        next = (next + 1) % ids.length;
        return id;
    }

    @Benchmark
    public Object findById() {
        return store.findById(nextId());
    }

    @Benchmark
    public Object newest50() {
        return store.newestPaid();
    }

    @Benchmark
    public Object insertOne() {
        return store.insertOne();
    }

    @Benchmark
    public Object insertBatch1000() {
        return store.insertBatch(1000);
    }

    @Benchmark
    public Object updateWithVersion() {
        return store.updateTotal(nextId());
    }

    @Benchmark
    public Object keysetTwoPages() {
        return store.keysetTwoPages();
    }
}
