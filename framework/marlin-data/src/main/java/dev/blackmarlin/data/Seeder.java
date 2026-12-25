package dev.blackmarlin.data;

/**
 * Data the app needs by name in development, such as an admin account or a product catalogue.
 * {@code marlin seed} runs every provider that implements it, lowest {@link #order()} first, then
 * fills the tables with generated rows. {@code marlin g seed <name>} writes one.
 *
 * <p>A seeder runs each time {@code marlin seed} does, so it should look before it inserts: find
 * the admin by email, and insert it only when it's missing.
 */
public interface Seeder {

    /**
     * Writes the data, usually through the app's repositories.
     *
     * @throws Exception to stop {@code marlin seed}, with the exception's message
     */
    void seed() throws Exception;

    /** Lower runs first; seeders with the same order run by class name. */
    default int order() {
        return 0;
    }
}
