package dev.blackmarlin.core.config;

import java.util.List;

/**
 * Reads a {@code @Config} record from config. The processor generates one per record, named
 * {@code <Record>_Config}; generated wiring binds it with {@link ConfigRecords#bind}.
 *
 * @param <T> the record
 */
public interface ConfigReader<T> {

    /**
     * The record type.
     *
     * @return the record's class
     */
    Class<T> type();

    /**
     * The key prefix from {@code @Config}, such as {@code payments}.
     *
     * @return the prefix
     */
    String prefix();

    /**
     * The module whose {@code config} lists the record, such as {@code com.acme.payments.PaymentsModule}.
     *
     * @return the module's class name, or empty when any module can ask for the record
     */
    default String module() {
        return "";
    }

    /**
     * Every key the record reads, nested records included.
     *
     * @return the keys in component order
     */
    List<ConfigKey> keys();

    /**
     * Reads, converts and validates every key.
     *
     * @param config the app's config
     * @return the record
     * @throws ConfigException listing every missing, invalid or unknown key
     */
    T read(Config config);

    /**
     * Queues the new values of {@code current}'s {@link Live} components, as read into
     * {@code fresh}. Generated readers implement it for records with live components.
     *
     * @param current the record the app holds
     * @param fresh   the record a reload just read
     * @param changes where to queue the new values
     */
    default void update(T current, T fresh, LiveChanges changes) {
    }
}
