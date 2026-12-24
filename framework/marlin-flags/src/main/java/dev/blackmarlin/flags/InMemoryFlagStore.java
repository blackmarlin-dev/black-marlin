package dev.blackmarlin.flags;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Flags in this process's memory, for tests and apps without a database; gone when it stops. */
public final class InMemoryFlagStore implements FlagStore {

    private final Map<String, FlagRule> flags = new TreeMap<>();

    @Override
    public synchronized List<FlagRule> all() {
        return List.copyOf(flags.values());
    }

    @Override
    public synchronized void save(FlagRule rule) {
        flags.put(rule.name(), rule);
    }

    @Override
    public synchronized boolean delete(String name) {
        return flags.remove(name) != null;
    }
}
