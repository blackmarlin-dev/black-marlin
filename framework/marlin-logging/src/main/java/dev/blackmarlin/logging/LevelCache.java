package dev.blackmarlin.logging;

/**
 * A logger's level, looked up once per settings change rather than on every call, so a disabled
 * {@code log.debug(...)} costs a volatile read and a comparison.
 */
final class LevelCache {

    private record Entry(int generation, Level level) {
    }

    private final String logger;
    private volatile Entry entry = new Entry(-1, Level.INFO);

    LevelCache(String logger) {
        this.logger = logger;
    }

    boolean shows(Level level) {
        Entry current = entry;
        int generation = Logging.generation();
        if (current.generation() != generation) {
            current = new Entry(generation, Logging.settings().levelFor(logger));
            entry = current;
        }
        return current.level().shows(level);
    }
}
