package dev.blackmarlin.core.metrics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The app's counters, gauges and timers. Inject it to add your own:
 *
 * <pre>{@code
 * Counter signups = metrics.counter("shop.signups", "Accounts created", "plan", plan.name());
 * signups.increment();
 * }</pre>
 *
 * Tags are given as name and value pairs. Keep their values to a small, known set, such as a
 * route template or a status class, never an id or a raw path: past
 * {@code marlin.metrics.max-series} series per metric, new tag values are counted under
 * {@code other}.
 */
public final class Metrics {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.metrics");
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]*(\\.[a-z0-9_]+)*");
    /** The request attribute that holds the app's metrics, for code that has a Context but no injection. */
    public static final String ATTRIBUTE = "marlin.metrics";
    /** The tag value series fold into once a metric has too many. */
    public static final String OTHER = "other";

    private final int maxSeries;
    private final Map<String, Family> families = new ConcurrentHashMap<>();

    /**
     * @param maxSeries how many tag combinations one metric may have
     */
    public Metrics(int maxSeries) {
        if (maxSeries < 1) {
            throw new IllegalArgumentException("marlin.metrics.max-series is " + maxSeries + ". Use 1 or more, such as 1000.");
        }
        this.maxSeries = maxSeries;
    }

    /**
     * The counter with these tags, created on first use.
     *
     * @param name        dotted lower case, such as {@code shop.signups}
     * @param description what it counts
     * @param tags        name and value pairs
     * @return the same counter for the same name and tags
     */
    public Counter counter(String name, String description, String... tags) {
        return (Counter) family(name, MetricFamily.Type.COUNTER, description, "", false).series(tags, Counter::new);
    }

    /**
     * A counter whose value is read from {@code count}, for counts another object already keeps.
     *
     * @param name        dotted lower case
     * @param description what it counts
     * @param count       read when metrics are collected; must only go up
     * @param tags        name and value pairs
     */
    public void counter(String name, String description, LongSupplier count, String... tags) {
        family(name, MetricFamily.Type.COUNTER, description, "", true).series(tags, () -> (DoubleSupplier) count::getAsLong);
    }

    /**
     * The timer with these tags, created on first use.
     *
     * @param name        dotted lower case, such as {@code shop.checkout}
     * @param description what it times
     * @param tags        name and value pairs
     * @return the same timer for the same name and tags
     */
    public Timer timer(String name, String description, String... tags) {
        return (Timer) family(name, MetricFamily.Type.TIMER, description, "seconds", false).series(tags, Timer::new);
    }

    /**
     * A value read when metrics are collected, such as connections in use. Registering the same
     * name and tags again replaces the supplier.
     *
     * @param name        dotted lower case
     * @param description what it measures
     * @param unit        {@code bytes}, {@code seconds}, or empty
     * @param value       read on each collection; must be quick and must not throw
     * @param tags        name and value pairs
     */
    public void gauge(String name, String description, String unit, DoubleSupplier value, String... tags) {
        family(name, MetricFamily.Type.GAUGE, description, unit, true).replace(tags, value);
    }

    /** Every metric with its series, sorted by name. */
    public List<MetricFamily> collect() {
        List<MetricFamily> out = new ArrayList<>();
        families.values().stream().sorted(Comparator.comparing(f -> f.name)).forEach(f -> out.add(f.collect()));
        return out;
    }

    /**
     * One metric's series, or empty.
     *
     * @param name the metric's name
     * @return the series, collected now
     */
    public List<MetricFamily.Series> series(String name) {
        Family f = families.get(name);
        return f == null ? List.of() : f.collect().series();
    }

    private Family family(String name, MetricFamily.Type type, String description, String unit, boolean read) {
        // Every request looks its timer up: a plain read first, since computeIfAbsent can lock.
        Family f = families.get(name);
        if (f == null) {
            f = create(name, type, description, unit, read);
        }
        if (f.type != type || f.read != read) {
            throw new IllegalArgumentException("Metric " + name + " is already a " + f.describe() + ". Give the "
                + describe(type, read) + " another name.");
        }
        return f;
    }

    private Family create(String name, MetricFamily.Type type, String description, String unit, boolean read) {
        Family f = families.computeIfAbsent(name, n -> {
            if (!NAME.matcher(n).matches()) {
                throw new IllegalArgumentException("The metric name '" + n + "' isn't allowed. Use dotted lower-case words,"
                    + " such as shop.orders.placed.");
            }
            return new Family(n, type, description, unit, read);
        });
        return f;
    }

    private static String describe(MetricFamily.Type type, boolean read) {
        return switch (type) {
            case COUNTER -> read ? "counter read from a supplier" : "counter";
            case GAUGE -> "gauge";
            case TIMER -> "timer";
        };
    }

    private final class Family {
        final String name;
        final MetricFamily.Type type;
        final String description;
        final String unit;
        final boolean read;
        final Map<List<String>, Object> series = new ConcurrentHashMap<>();
        List<String> keys;
        volatile boolean warned;

        Family(String name, MetricFamily.Type type, String description, String unit, boolean read) {
            this.name = name;
            this.type = type;
            this.description = description;
            this.unit = unit;
            this.read = read;
        }

        String describe() {
            return Metrics.describe(type, read);
        }

        Object series(String[] tags, java.util.function.Supplier<Object> create) {
            List<String> key = key(tags);
            Object found = series.get(key);
            if (found != null) {
                return found;
            }
            synchronized (this) {
                found = series.get(key);
                if (found != null) {
                    return found;
                }
                if (series.size() >= maxSeries) {
                    key = overflow(key);
                    found = series.get(key);
                    if (found != null) {
                        return found;
                    }
                }
                Object created = create.get();
                series.put(key, created);
                return created;
            }
        }

        synchronized void replace(String[] tags, DoubleSupplier value) {
            List<String> key = key(tags);
            if (!series.containsKey(key) && series.size() >= maxSeries) {
                key = overflow(key);
            }
            series.put(key, value);
        }

        /** The tag values in order, after checking the names match earlier series. */
        private List<String> key(String[] tags) {
            if (tags.length % 2 != 0) {
                throw new IllegalArgumentException("Tags for metric " + name + " come in name and value pairs, but "
                    + tags.length + (tags.length == 1 ? " string was" : " strings were") + " given: " + Arrays.toString(tags)
                    + ". Give each tag name a value, such as \"plan\", \"pro\".");
            }
            String[] values = new String[tags.length / 2];
            List<String> known = keys;
            // The usual case, on every request: the names match the first use; only the values are copied.
            if (known != null && known.size() == values.length) {
                boolean same = true;
                for (int i = 0; i < values.length && same; i++) {
                    same = known.get(i).equals(tags[2 * i]);
                    values[i] = tags[2 * i + 1] == null ? "" : tags[2 * i + 1];
                }
                if (same) {
                    return Arrays.asList(values);
                }
            }
            List<String> names = new ArrayList<>(values.length);
            for (int i = 0; i < tags.length; i += 2) {
                names.add(tags[i]);
                values[i / 2] = tags[i + 1] == null ? "" : tags[i + 1];
            }
            if (known == null) {
                synchronized (this) {
                    if (keys == null) {
                        for (String n : names) {
                            if (n == null || !NAME.matcher(n).matches() || n.contains(".")) {
                                throw new IllegalArgumentException("The tag name '" + n + "' on metric " + name
                                    + " isn't allowed. Use lower-case words joined by _, such as status_class.");
                            }
                        }
                        keys = List.copyOf(names);
                    }
                    known = keys;
                }
            }
            if (!known.equals(names)) {
                throw new IllegalArgumentException("Metric " + name + " has tags " + known + ", but was used with " + names
                    + ". Use the same tag names, in the same order, every time.");
            }
            return Arrays.asList(values);
        }

        private List<String> overflow(List<String> key) {
            if (!warned) {
                warned = true;
                LOG.log(System.Logger.Level.WARNING, "Metric " + name + " reached " + maxSeries + " series, so new tag values"
                    + " are counted under '" + OTHER + "'. Tag it with a small set of values (a route template, not a path),"
                    + " or raise marlin.metrics.max-series.");
            }
            return java.util.Collections.nCopies(key.size(), OTHER);
        }

        MetricFamily collect() {
            List<String> names = keys == null ? List.of() : keys;
            List<MetricFamily.Series> out = new ArrayList<>(series.size());
            for (Map.Entry<List<String>, Object> e : series.entrySet()) {
                Map<String, String> tags = new LinkedHashMap<>();
                for (int i = 0; i < names.size(); i++) {
                    tags.put(names.get(i), e.getKey().get(i));
                }
                out.add(switch (e.getValue()) {
                    case Counter c -> new MetricFamily.Series(tags, c.count(), null);
                    case Timer t -> {
                        Timer.Snapshot s = t.snapshot();
                        yield new MetricFamily.Series(tags, s.count(), s);
                    }
                    case DoubleSupplier d -> new MetricFamily.Series(tags, read(d), null);
                    default -> throw new IllegalStateException(e.getValue().getClass().getName());
                });
            }
            out.sort(Comparator.comparing(s -> s.tags().values().toString()));
            return new MetricFamily(name, type, description, unit, out);
        }

        private double read(DoubleSupplier value) {
            try {
                return value.getAsDouble();
            } catch (RuntimeException e) {
                return Double.NaN;
            }
        }
    }
}
