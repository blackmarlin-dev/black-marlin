package dev.blackmarlin.flags;

import java.util.List;

/** Where flags that change at runtime are kept: {@link DatabaseFlagStore}, or {@link InMemoryFlagStore} for tests. */
public interface FlagStore {

    /** Every stored flag. */
    List<FlagRule> all();

    /** Adds or replaces a flag. */
    void save(FlagRule rule);

    /** Deletes a flag; false when there was none. */
    boolean delete(String name);
}
