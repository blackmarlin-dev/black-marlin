package dev.blackmarlin.core.config;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code @Config} records an app has read. Generated wiring calls {@link #bind} where a
 * provider asks for a record, so each record is read once, when first needed, and shared.
 */
public final class ConfigRecords {

    /**
     * A record and the reader that made it.
     *
     * @param reader the generated reader
     * @param value  the record
     * @param <T>    the record type
     */
    public record Bound<T>(ConfigReader<T> reader, T value) {
    }

    private final List<Bound<?>> bound = new ArrayList<>();

    /**
     * The record for {@code type}: read now if it hasn't been, or the instance a test overrode it
     * with.
     *
     * @param c      the app's container
     * @param type   the record type
     * @param reader its generated reader
     * @param <T>    the record type
     * @return the record
     * @throws ConfigException when a key is missing, invalid or unknown
     */
    public static <T> T bind(Container c, Class<T> type, ConfigReader<T> reader) {
        ConfigRecords records = c.shared(ConfigRecords.class, ConfigRecords::new);
        return c.shared(type, () -> {
            T value = reader.read(c.get(Config.class));
            records.add(new Bound<>(reader, value));
            return value;
        });
    }

    private synchronized void add(Bound<?> record) {
        bound.add(record);
    }

    /**
     * Every record read so far, in the order they were read.
     *
     * @return the records
     */
    public synchronized List<Bound<?>> all() {
        return List.copyOf(bound);
    }
}
