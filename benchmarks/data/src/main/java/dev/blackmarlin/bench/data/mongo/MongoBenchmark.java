package dev.blackmarlin.bench.data.mongo;

import java.util.concurrent.TimeUnit;
import org.bson.types.ObjectId;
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
 * The same operations on each stack, one caller at a time, against the same MongoDB. Reported as
 * average time per operation, which includes the round trips to the database.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class MongoBenchmark {

    /** marlin: generated repository and codec. driver: the MongoDB Java driver with org.bson.Document by hand. */
    @Param({"marlin", "driver"})
    public String stack;

    private MongoStore store;
    private ObjectId[] ids;
    private int next;

    @Setup(Level.Trial)
    public void setUp() {
        MongoData.prepare();
        ids = MongoData.sampleIds(10_000);
        store = switch (stack) {
            case "marlin" -> new MarlinMongoStore();
            case "driver" -> new DriverStore();
            default -> throw new IllegalArgumentException("Unknown stack " + stack + ": use marlin or driver.");
        };
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        store.close();
    }

    private ObjectId nextId() {
        ObjectId id = ids[next];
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
        return store.insertBatch(1_000);
    }

    @Benchmark
    public Object updateWithVersion() {
        return store.updateTotal(nextId());
    }
}
